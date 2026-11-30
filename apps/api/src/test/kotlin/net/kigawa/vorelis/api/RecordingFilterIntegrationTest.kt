package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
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
}
