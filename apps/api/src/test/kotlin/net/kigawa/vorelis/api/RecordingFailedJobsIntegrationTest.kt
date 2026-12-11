package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Duration
import java.time.Instant
import java.util.UUID

class RecordingFailedJobsIntegrationTest {
    @Test
    fun `failedJobs filter returns only sessions with permanently failed jobs, with the flag`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(702u, "Guild F")
                val channel = db.channels.upsert(guild.id, 802u, "voice-f")
                fun session(status: RecordingStatus): RecordingSession {
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    return checkNotNull(db.sessions.find(id))
                }
                fun failPermanently(sessionId: UUID, type: String, key: String) {
                    val enqueued = db.jobs.enqueue(type, JsonPrimitive("f"), key, sessionId = sessionId)
                    val claimed = db.jobs.claim("worker-a", Duration.ofMinutes(5), 10).single { it.id == enqueued.id }
                    db.jobs.failPermanently(claimed, "boom")
                }
                // Completed but the summary job died: the artifact is missing.
                val incomplete = session(RecordingStatus.COMPLETED)
                failPermanently(incomplete.id, JobTypes.GENERATE_SUMMARY, "incomplete-summary")
                // A clean completed session …
                val clean = session(RecordingStatus.COMPLETED)
                db.jobs.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive("ok"), "clean-mix", sessionId = clean.id)
                // … and a failed-status session whose mix died.
                val failed = session(RecordingStatus.FAILED)
                failPermanently(failed.id, JobTypes.MIX_AUDIO, "failed-mix")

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
                    assertEquals(3, all.size)
                    assertEquals(
                        setOf(incomplete.id.toString(), failed.id.toString()),
                        all.filter { it.failedJobs }.map { it.id }.toSet(),
                    )

                    val filtered = list("&failedJobs=true")
                    assertEquals(
                        setOf(incomplete.id.toString(), failed.id.toString()),
                        filtered.map { it.id }.toSet(),
                    )
                    assertTrue(filtered.all { it.failedJobs })

                    val rest = list("&failedJobs=false")
                    assertEquals(listOf(clean.id.toString()), rest.map { it.id })
                    assertTrue(rest.none { it.failedJobs })

                    // A recording that is still draining its queue keeps its failure visible too.
                    val processing = session(RecordingStatus.PROCESSING)
                    failPermanently(processing.id, JobTypes.TRANSCRIBE_AUDIO, "processing-stt")
                    val flagged = list("").single { it.id == processing.id.toString() }
                    assertTrue(flagged.failedJobs)
                }
            }
        }
    }
}
