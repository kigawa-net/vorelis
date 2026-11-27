package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.DriverManager
import java.util.UUID

class RecordingDeleteIntegrationTest {
    @Test
    fun `DELETE queues a deletion job, audits the request, and enforces membership, state and rate limits`() {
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
                val completed = db.sessions.create(a.id, channelA.id).id
                db.sessions.transition(completed, RecordingStatus.IDLE, RecordingStatus.COMPLETED)
                val inProgress = db.sessions.create(a.id, channelA.id).id
                db.sessions.transition(inProgress, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                val otherGuild = db.sessions.create(b.id, channelB.id).id
                db.sessions.transition(otherGuild, RecordingStatus.IDLE, RecordingStatus.COMPLETED)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            RepositoryAuditSink(db.auditLogs), deletions = JobRecordingDeletionQueue(db.jobs),
                        ) { _, _, _ -> "https://s3.example.test/signed" }
                    }
                    val session = tokens.issue("42", setOf(a.id.toString()))

                    val accepted = client.delete("/api/v1/recordings/$completed") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.Accepted, accepted.status)
                    assertEquals("""{"status":"accepted"}""", accepted.bodyAsText())
                    val again = client.delete("/api/v1/recordings/$completed") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.Accepted, again.status)

                    assertError(client.delete("/api/v1/recordings/$otherGuild") { bearerAuth(session) }, HttpStatusCode.NotFound, "not_found")
                    assertError(
                        client.delete("/api/v1/recordings/${UUID.randomUUID()}") { bearerAuth(session) },
                        HttpStatusCode.NotFound, "not_found",
                    )
                    assertError(
                        client.delete("/api/v1/recordings/$inProgress") { bearerAuth(session) },
                        HttpStatusCode.Conflict, "recording_in_progress",
                    )
                    assertError(client.delete("/api/v1/recordings/$completed"), HttpStatusCode.Unauthorized, "unauthorized")
                    assertEquals(
                        HttpStatusCode.Forbidden,
                        client.delete("/api/v1/recordings/$completed") {
                            bearerAuth(session)
                            header("Sec-Fetch-Site", "cross-site")
                        }.status,
                    )
                }

                // One job per session, however many requests arrive.
                assertEquals(1L, deletionJobs(mariaDb, completed))
                val payload = jobPayload(mariaDb, completed)
                assertTrue(payload.contains("\"source\":\"api\""), payload)
                assertEquals(0L, deletionJobs(mariaDb, inProgress))
                assertEquals(0L, deletionJobs(mariaDb, otherGuild))

                val requested = db.auditLogs.listBySession(completed).filter { it.action == "recording.delete_requested" }
                assertEquals(2, requested.size)
                assertEquals(a.id, requested.first().guildId)
                assertEquals(42uL, requested.first().actorUserId)
                assertEquals(completed.toString(), requested.first().details["recordingId"].toString().trim('"'))
                val denied = db.auditLogs.listBySession(otherGuild).single()
                assertEquals("access.denied", denied.action)
            }
        }
    }

    @Test
    fun `DELETE is rate limited like other authenticated requests`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(301u, "Guild")
                val channel = db.channels.upsert(guild.id, 401u, "voice")
                val recording = db.sessions.create(guild.id, channel.id).id
                db.sessions.transition(recording, RecordingStatus.IDLE, RecordingStatus.COMPLETED)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            RepositoryAuditSink(db.auditLogs), RateLimiter(RateLimitConfig(perMinute = 2)),
                            deletions = JobRecordingDeletionQueue(db.jobs),
                        ) { _, _, _ -> "https://s3.example.test/signed" }
                    }
                    val session = tokens.issue("42", setOf(guild.id.toString()))
                    repeat(2) {
                        assertEquals(HttpStatusCode.Accepted, client.delete("/api/v1/recordings/$recording") { bearerAuth(session) }.status)
                    }
                    val limited: HttpResponse = client.delete("/api/v1/recordings/$recording") { bearerAuth(session) }
                    assertError(limited, HttpStatusCode.TooManyRequests, "rate_limited")
                    assertTrue(limited.headers[HttpHeaders.RetryAfter] != null)
                }
            }
        }
    }

    private fun deletionJobs(mariaDb: MariaDBContainer, session: UUID): Long = query(mariaDb,
        "SELECT COUNT(*) FROM processing_jobs WHERE type = 'DELETE_RECORDING' AND session_id = ${bin(session)}",
    ) { rs -> rs.next(); rs.getLong(1) }

    private fun jobPayload(mariaDb: MariaDBContainer, session: UUID): String = query(mariaDb,
        "SELECT payload FROM processing_jobs WHERE type = 'DELETE_RECORDING' AND session_id = ${bin(session)}",
    ) { rs -> rs.next(); rs.getString(1) }

    private fun bin(id: UUID) = "UNHEX(REPLACE('$id', '-', ''))"

    private fun <T> query(mariaDb: MariaDBContainer, sql: String, read: (java.sql.ResultSet) -> T): T =
        DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password)
            .use { c -> c.createStatement().use { s -> s.executeQuery(sql).use(read) } }
}
