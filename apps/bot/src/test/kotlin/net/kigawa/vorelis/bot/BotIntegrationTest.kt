package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import net.kigawa.vorelis.audio.OpusPackReader
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.mariadb.MariaDBContainer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

class BotIntegrationTest {
    @Test
    fun `injected packets spool before uploads and repeated shutdown requests queue one finalize`(@TempDir root: Path) {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { persistence ->
                val spool = LocalSpool(root)
                val recording = prepareRecording(persistence, spool, 1u, "Guild", 2u, "Voice", 60_000, ConsentGate.ALLOW_ALL)
                val sessionId = recording.sessionId
                val guild = checkNotNull(persistence.guilds.findByDiscordId(1u))
                val channel = checkNotNull(persistence.channels.findByDiscordId(2u))
                val initial = checkNotNull(persistence.sessions.find(sessionId))
                assertEquals(guild.id, channel.guildId)
                assertEquals(guild.id, initial.guildId)
                assertEquals(channel.id, initial.channelId)
                assertEquals(RecordingStatus.IDLE, initial.status)

                val first = ObjectKey(1u, 2u, sessionId, 3u, 1)
                val stop = CompletableDeferred<Unit>()
                val connected = CompletableDeferred<Unit>()
                runBlocking {
                    recording.run(
                        stop, connected, CompletableDeferred(),
                        connect = {
                            assertEquals(RecordingStatus.CONNECTING, persistence.sessions.find(sessionId)?.status)
                            connected.complete(Unit)
                        },
                        setReceiver = { handler ->
                            if (handler != null) {
                                assertEquals(RecordingStatus.RECORDING, persistence.sessions.find(sessionId)?.status)
                                assertTrue(handler.offer(packet(0)))
                                assertTrue(handler.offer(packet(59_980)))
                                assertTrue(handler.offer(packet(60_000)))
                                assertTrue(stop.complete(Unit))
                                assertFalse(stop.complete(Unit))
                            }
                        },
                    )
                }
                val stopped = checkNotNull(persistence.sessions.find(sessionId))
                assertEquals(RecordingStatus.FINALIZING, stopped.status)
                assertNotNull(stopped.startedAt)
                assertNotNull(stopped.endedAt)

                val jobs = persistence.jobs.claim("bot-test", Duration.ofMinutes(1), limit = 10)
                assertEquals(3, jobs.size)
                assertTrue(jobs.all { it.sessionId == sessionId })
                val uploads = jobs.filter { it.type == JobTypes.UPLOAD_SEGMENT }.associateBy { it.idempotencyKey }
                val second = first.copy(segment = 2)
                assertEquals(listOf(first, second), spool.list().map { it.key })
                for ((key, times) in listOf(first to listOf(0L, 59_980L), second to listOf(60_000L))) {
                    val upload = uploads.getValue("UPLOAD_SEGMENT:$key")
                    val trackId = UUID.fromString(upload.payload.jsonObject.getValue("trackId").jsonPrimitive.content)
                    val track = checkNotNull(persistence.tracks.find(trackId))
                    assertEquals(sessionId, track.sessionId)
                    assertEquals(3uL, track.userId)
                    assertEquals(1u, track.ssrc)
                    assertEquals(buildJsonObject {
                        put("objectKey", key.toString())
                        put("trackId", trackId.toString())
                        put("startMillis", times.first())
                        put("endMillis", times.last())
                        put("packetCount", times.size)
                    }, upload.payload)
                    OpusPackReader(Files.newInputStream(root.resolve(key.toString()))).use { reader ->
                        for (time in times) assertEquals(time, (reader.read() as OpusPackReader.Record.Packet).value.sessionMillis)
                        assertEquals(null, reader.read())
                    }
                }
                val finalize = jobs.single { it.type == JobTypes.FINALIZE_RECORDING }
                assertEquals("FINALIZE_RECORDING:$sessionId", finalize.idempotencyKey)
                assertEquals(buildJsonObject { put("sessionId", sessionId.toString()) }, finalize.payload)
                assertFalse(persistence.finalizeRecording(sessionId, checkNotNull(stopped.endedAt), maxAttempts = 12))
                assertTrue(persistence.jobs.claim("bot-test", Duration.ofMinutes(1)).isEmpty())
            }
        }
    }
}
