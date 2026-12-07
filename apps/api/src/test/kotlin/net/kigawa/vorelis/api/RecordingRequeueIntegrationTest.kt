package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonPrimitive
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.api.ExportKey
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.util.UUID

class RecordingRequeueIntegrationTest {
    @Test
    fun `POST requeue revives a failed job, queues a missing stage, and rejects states without work`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(401u, "Guild")
                val channel = db.channels.upsert(guild.id, 501u, "voice")
                fun session(status: RecordingStatus): UUID {
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    return id
                }

                // A permanently failed mix: the requeue must put the same job back as PENDING.
                val failedMix = session(RecordingStatus.PROCESSING)
                val mixJob = db.jobs.enqueue(
                    JobTypes.MIX_AUDIO, JsonPrimitive(failedMix.toString()), "MIX_AUDIO:$failedMix",
                    sessionId = failedMix,
                )
                db.jobs.failPermanently(
                    db.jobs.claim("worker", Duration.ofMinutes(1)).single { it.id == mixJob.id }, "boom",
                )
                assertEquals(JobStatus.FAILED, db.jobs.find(mixJob.id)?.status)

                // Stuck before any job was queued: the next stage must be created from scratch.
                val stuckFinalize = session(RecordingStatus.FINALIZING)
                // Something is already running: requeueing would duplicate the worker's own job.
                val busy = session(RecordingStatus.PROCESSING)
                db.jobs.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive(busy.toString()), "MIX_AUDIO:$busy", sessionId = busy)
                // Nothing to do in these states.
                val completed = session(RecordingStatus.COMPLETED)
                val recording = session(RecordingStatus.RECORDING)
                val failedSession = session(RecordingStatus.FAILED)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            deletions = JobRecordingDeletionQueue(db.jobs),
                            requeues = JobRecordingRequeue(db.jobs),
                            signDownload = { _: ExportKey, _: Duration, _: Boolean -> "https://s3.example.test/signed" },
                        )
                    }
                    val bearer = tokens.issue("42", setOf(guild.id.toString()))
                    suspend fun post(id: UUID) = client.post("/api/v1/recordings/$id/requeue") { bearerAuth(bearer) }

                    val revived = post(failedMix)
                    assertEquals(HttpStatusCode.Accepted, revived.status)
                    assertEquals("""{"status":"accepted","queued":["MIX_AUDIO"]}""", revived.bodyAsText())
                    val revivedJob = checkNotNull(db.jobs.find(mixJob.id))
                    assertEquals(JobStatus.PENDING, revivedJob.status)
                    assertEquals(0, revivedJob.attempts)

                    val queued = post(stuckFinalize)
                    assertEquals(HttpStatusCode.Accepted, queued.status)
                    assertTrue(""""queued":["FINALIZE_RECORDING"]""" in queued.bodyAsText(), queued.bodyAsText())
                    val finalizeJob = checkNotNull(
                        db.jobs.listBySession(stuckFinalize).singleOrNull { it.type == JobTypes.FINALIZE_RECORDING },
                    )
                    assertEquals(JobStatus.PENDING, finalizeJob.status)
                    assertEquals("""{"sessionId":"$stuckFinalize"}""", finalizeJob.payload.toString())

                    for (nothing in listOf(busy, completed, recording, failedSession)) {
                        assertError(post(nothing), HttpStatusCode.Conflict, "nothing_to_requeue")
                    }
                    // The running job was not duplicated.
                    assertEquals(1, db.jobs.listBySession(busy).size)
                }
            }
        }
    }

    @Test
    fun `requeue is refused across guilds, needs a session, and checks the origin`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val ours = db.guilds.upsert(402u, "Ours")
                val theirs = db.guilds.upsert(403u, "Theirs")
                val ourChannel = db.channels.upsert(ours.id, 502u, "voice")
                val theirChannel = db.channels.upsert(theirs.id, 503u, "voice")
                val oursStuck = db.sessions.create(ours.id, ourChannel.id).id
                db.sessions.transition(oursStuck, RecordingStatus.IDLE, RecordingStatus.PROCESSING)
                val theirsStuck = db.sessions.create(theirs.id, theirChannel.id).id
                db.sessions.transition(theirsStuck, RecordingStatus.IDLE, RecordingStatus.PROCESSING)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            deletions = JobRecordingDeletionQueue(db.jobs),
                            requeues = JobRecordingRequeue(db.jobs),
                            signDownload = { _: ExportKey, _: Duration, _: Boolean -> "https://s3.example.test/signed" },
                        )
                    }
                    val bearer = tokens.issue("42", setOf(ours.id.toString()))

                    assertError(
                        client.post("/api/v1/recordings/$theirsStuck/requeue") { bearerAuth(bearer) },
                        HttpStatusCode.NotFound, "not_found",
                    )
                    assertError(
                        client.post("/api/v1/recordings/$oursStuck/requeue"),
                        HttpStatusCode.Unauthorized, "unauthorized",
                    )
                    val crossSite = client.post("/api/v1/recordings/$oursStuck/requeue") {
                        bearerAuth(bearer)
                        header(HttpHeaders.Origin, "https://evil.example.test")
                    }
                    assertError(crossSite, HttpStatusCode.Forbidden, "forbidden")

                    // Nothing was queued for the refused attempts.
                    assertEquals(emptyList<String>(), db.jobs.listBySession(theirsStuck).map { it.type })
                    assertEquals(emptyList<String>(), db.jobs.listBySession(oursStuck).map { it.type })
                    assertTrue(db.auditLogs.listBySession(theirsStuck).none { it.action == "recording.requeued" })
                }
            }
        }
    }
}
