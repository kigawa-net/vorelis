package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Instant
import java.util.UUID

class RecordingFilterIntegrationTest {
    @Test
    fun `recordings list filters by status and hasTranscript, keeps paging, and rejects bad values`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val a = db.guilds.upsert(101u, "Guild A")
                val b = db.guilds.upsert(102u, "Guild B")
                val channelA = db.channels.upsert(a.id, 201u, "voice-a")
                val channelB = db.channels.upsert(b.id, 202u, "voice-b")
                fun session(guild: UUID, channel: UUID, status: RecordingStatus): UUID {
                    val id = db.sessions.create(guild, channel).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    return id
                }
                val recording = session(a.id, channelA.id, RecordingStatus.RECORDING)
                val processing = session(a.id, channelA.id, RecordingStatus.PROCESSING)
                val completedWith = session(a.id, channelA.id, RecordingStatus.COMPLETED)
                val completedWithout = session(a.id, channelA.id, RecordingStatus.COMPLETED)
                val otherGuild = session(b.id, channelB.id, RecordingStatus.RECORDING)
                db.transcripts.save(completedWith, "ja", "m", "text", 1.0, emptyList())
                db.transcripts.save(otherGuild, "ja", "m", "text", 1.0, emptyList())

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ -> "x" }
                    }
                    val session = tokens.issue("42", setOf(a.id.toString()))
                    suspend fun ids(query: String): Set<String> {
                        val response = client.get("/api/v1/recordings?guildId=${a.id}$query") { bearerAuth(session) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        return response.json<List<RecordingSummary>>().map { it.id }.toSet()
                    }
                    fun s(vararg id: UUID) = id.map { it.toString() }.toSet()

                    assertEquals(s(recording, processing, completedWith, completedWithout), ids(""))
                    assertEquals(s(recording, processing), ids("&status=RECORDING,PROCESSING"))
                    assertEquals(s(recording, processing), ids("&status=recording, Processing"))
                    assertEquals(s(recording), ids("&status=RECORDING"))
                    assertEquals(s(completedWith), ids("&hasTranscript=true"))
                    assertEquals(s(recording, processing, completedWithout), ids("&hasTranscript=false"))
                    assertEquals(s(completedWith), ids("&status=COMPLETED&hasTranscript=true"))
                    assertEquals(s(completedWithout), ids("&status=COMPLETED&hasTranscript=false"))
                    assertEquals(emptySet<String>(), ids("&status=RECORDING&hasTranscript=true"))
                    assertEquals(2, ids("&status=COMPLETED&limit=1&offset=0").size + ids("&status=COMPLETED&limit=1&offset=1").size)
                    assertEquals(emptySet<String>(), ids("&status=COMPLETED&limit=1&offset=2"))

                    for (bad in listOf("&status=NOPE", "&status=RECORDING,", "&status=", "&hasTranscript=yes", "&hasTranscript=")) {
                        assertError(client.get("/api/v1/recordings?guildId=${a.id}$bad") { bearerAuth(session) },
                            HttpStatusCode.BadRequest, "bad_request")
                    }
                    assertError(client.get("/api/v1/recordings?guildId=${b.id}&hasTranscript=true") { bearerAuth(session) },
                        HttpStatusCode.Forbidden, "forbidden")
                }
            }
        }
    }

    @Test
    fun `stuck filter returns only post-processing that stopped progressing, with the stuck flag`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(201u, "Guild C")
                val channel = db.channels.upsert(guild.id, 301u, "voice-c")
                // The API derives its own cutoff from the clock, so use times relative to now.
                fun session(status: RecordingStatus, endedAt: Instant?): RecordingSession {
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    endedAt?.let {
                        db.sessions.setStartedAt(id, it.minusSeconds(600))
                        db.sessions.setEndedAt(id, it)
                    }
                    return checkNotNull(db.sessions.find(id))
                }
                val now = Instant.now()
                // Ended long ago with nothing queued: the definition of stuck.
                val stuck = session(RecordingStatus.PROCESSING, now.minusSeconds(1800))
                // Same state but the worker still has a job to run.
                val busy = session(RecordingStatus.PROCESSING, now.minusSeconds(1800))
                db.jobs.enqueue(
                    net.kigawa.vorelis.persistence.JobTypes.MIX_AUDIO,
                    kotlinx.serialization.json.JsonPrimitive(busy.id.toString()),
                    "MIX_AUDIO:${busy.id}", sessionId = busy.id,
                )
                // Finished moments ago, inside the 15 minute window, so not stuck yet.
                val fresh = session(RecordingStatus.FINALIZING, now.minusSeconds(60))
                val recording = session(RecordingStatus.RECORDING, null)
                val completed = session(RecordingStatus.COMPLETED, now.minusSeconds(1800))

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ -> "x" }
                    }
                    val bearer = tokens.issue("42", setOf(guild.id.toString()))
                    suspend fun list(query: String): List<RecordingSummary> {
                        val response = client.get("/api/v1/recordings?guildId=${guild.id}$query") { bearerAuth(bearer) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        return response.json()
                    }

                    val all = list("")
                    assertEquals(5, all.size)
                    assertEquals(setOf(stuck.id.toString()), all.filter { it.stuck }.map { it.id }.toSet())

                    val filtered = list("&stuck=true")
                    assertEquals(listOf(stuck.id.toString()), filtered.map { it.id })
                    assertTrue(filtered.single().stuck)

                    // "stuck=false" means the complement, mirroring hasTranscript=false.
                    val notStuck = list("&stuck=false")
                    // busy is not stuck (the worker still has its job), so it belongs to the complement.
                    assertEquals(
                        setOf(fresh.id.toString(), recording.id.toString(), completed.id.toString(), busy.id.toString()),
                        notStuck.map { it.id }.toSet(),
                    )
                    assertEquals(emptySet<String>(), notStuck.filter { it.stuck }.map { it.id }.toSet())

                    // The other filters keep working alongside the new one.
                    assertEquals(
                        setOf(stuck.id.toString(), busy.id.toString()),
                        list("&status=PROCESSING").map { it.id }.toSet(),
                    )
                    assertEquals(
                        setOf(stuck.id.toString()),
                        list("&status=PROCESSING&stuck=true").map { it.id }.toSet(),
                    )

                    for (bad in listOf("&stuck=yes", "&stuck=")) {
                        assertError(client.get("/api/v1/recordings?guildId=${guild.id}$bad") { bearerAuth(bearer) },
                            HttpStatusCode.BadRequest, "bad_request")
                    }
                }
            }
        }
    }
}
