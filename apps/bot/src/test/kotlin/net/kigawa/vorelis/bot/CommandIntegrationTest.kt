package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.mariadb.MariaDBContainer
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class CommandIntegrationTest {
    @Test
    fun `commands drive the session state in the database and only consented speakers are stored`(@TempDir root: Path) {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { persistence ->
                val guild = persistence.guilds.upsert(1u, "Guild")
                val consent = ConsentService(RepositoryConsentStore(persistence.consents, guild.id)) { action, user ->
                    persistence.auditLogs.record(guild.id, user, action, buildJsonObject { put("source", "test") })
                }
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val ready = CompletableDeferred<Unit>()
                val spool = LocalSpool(root)
                val control = RecordingControl(
                    scope, 2u, consent,
                    { channel ->
                        val recording = prepareRecording(
                            persistence, spool, 1u, "Guild", channel, "Voice", 60_000, consent,
                            displayNameFor = { if (it == 3uL) "Alice" else null },
                        )
                        PreparedRecording(recording.sessionId, channel) { stop ->
                            val connected = CompletableDeferred<Unit>()
                            recording.run(
                                stop, connected, CompletableDeferred(),
                                connect = { connected.complete(Unit) },
                                setReceiver = { handler ->
                                    if (handler != null) {
                                        handler.offer(packet(0, userId = 3))
                                        handler.offer(packet(20, userId = 4))
                                        handler.offer(packet(40, userId = 3))
                                        ready.complete(Unit)
                                    }
                                },
                            )
                        }
                    },
                    { persistence.sessions.find(it)?.status },
                )
                val handler = RecordCommandHandler(control, consent)
                val admin = Actor(1u, true)
                runBlocking {
                    handler.handle(RecordSubcommand.CONSENT, Actor(3u, false))
                    assertEquals(setOf(3uL), persistence.consents.listGranted(guild.id))

                    assertTrue(handler.handle(RecordSubcommand.START, Actor(3u, false)).contains("サーバー管理権限"))
                    val started = assertInstanceOf(StartResult.Started::class.java, control.start(admin))
                    ready.await()
                    assertEquals(RecordingStatus.RECORDING, persistence.sessions.find(started.sessionId)?.status)
                    assertInstanceOf(StartResult.AlreadyRecording::class.java, control.start(admin))

                    val stopped = assertInstanceOf(StopResult.Stopped::class.java, control.stop(admin))
                    assertTrue(stopped.finished)
                    val session = checkNotNull(persistence.sessions.find(started.sessionId))
                    assertEquals(RecordingStatus.FINALIZING, session.status)
                    assertNotNull(session.endedAt)

                    val jobs = persistence.jobs.claim("test", Duration.ofMinutes(1), limit = 10)
                    val uploads = jobs.filter { it.type == JobTypes.UPLOAD_SEGMENT }
                    assertEquals(1, uploads.size)
                    assertEquals(1, jobs.count { it.type == JobTypes.FINALIZE_RECORDING })
                    assertEquals(listOf(3uL), spool.list().map { it.key.userId.toULong() })
                    assertEquals(listOf(3uL), persistence.tracks.listBySession(started.sessionId).map { it.userId })
                    assertEquals(listOf("Alice"), persistence.tracks.listBySession(started.sessionId).map { it.displayName })
                }
                scope.cancel()
            }
        }
    }
}
