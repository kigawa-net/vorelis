package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Duration
import java.util.UUID

class RecordingFinishIntegrationTest {
    @Test
    fun `POST finish moves an orphaned live session to post-processing and rejects the rest`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(601u, "Guild")
                var channelSeq = 701uL
                fun live(): UUID {
                    val channel = db.channels.upsert(guild.id, channelSeq++, "voice-$channelSeq")
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                    // finalizeRecording sets ended_at: the CHECK needs started_at first (like startRecording).
                    db.sessions.setStartedAt(id, java.time.Instant.now())
                    return id
                }

                // No lease row at all: the recorder is gone.
                val orphaned = live()
                // A live lease holder: finishing by hand must not race the bot.
                val held = live()
                val heldChannel = checkNotNull(db.sessions.find(held)).channelId
                db.leases.acquire(guild.id, heldChannel, held, "owner", Duration.ofMinutes(1))
                // Orphaned but a job is still queued: the worker owns it (a type the API jobs view includes).
                val busy = live()
                db.jobs.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive(busy.toString()), "MIX_AUDIO:$busy", sessionId = busy)
                // Not live: post-processing and terminal states go through requeue, not finish.
                val processing = db.sessions.create(guild.id, db.channels.upsert(guild.id, channelSeq++, "voice-p").id).id
                db.sessions.transition(processing, RecordingStatus.IDLE, RecordingStatus.PROCESSING)
                val completed = db.sessions.create(guild.id, db.channels.upsert(guild.id, channelSeq++, "voice-c").id).id
                db.sessions.transition(completed, RecordingStatus.IDLE, RecordingStatus.COMPLETED)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            auditSink = RepositoryAuditSink(db.auditLogs),
                            deletions = JobRecordingDeletionQueue(db.jobs),
                            requeues = JobRecordingRequeue(db.jobs),
                            signDownload = { _: ExportKey, _: Duration, _: Boolean -> "https://s3.example.test/signed" },
                        )
                    }
                    val bearer = tokens.issue("42", setOf(guild.id.toString()))
                    suspend fun post(id: UUID) = client.post("/api/v1/recordings/$id/finish") { bearerAuth(bearer) }

                    val done = post(orphaned)
                    assertEquals(HttpStatusCode.Accepted, done.status)
                    assertEquals("""{"status":"accepted"}""", done.bodyAsText())
                    val finished = checkNotNull(db.sessions.find(orphaned))
                    assertEquals(RecordingStatus.FINALIZING, finished.status)
                    assertNotNull(finished.endedAt)
                    val finalizeJob = checkNotNull(
                        db.jobs.listBySession(orphaned).singleOrNull { it.type == JobTypes.FINALIZE_RECORDING },
                    )
                    assertEquals(JobStatus.PENDING, finalizeJob.status)

                    // The detail now reads as post-processing, no longer orphaned.
                    val detail = client.get("/api/v1/recordings/$orphaned") { bearerAuth(bearer) }
                    assertEquals(HttpStatusCode.OK, detail.status)
                    val body = detail.json<RecordingDetail>()
                    assertEquals(RecordingStatus.FINALIZING, body.status)
                    assertFalse(body.orphaned)

                    assertError(post(held), HttpStatusCode.Conflict, "not_orphaned")
                    assertError(post(busy), HttpStatusCode.Conflict, "jobs_running")
                    assertError(post(processing), HttpStatusCode.Conflict, "not_orphaned")
                    assertError(post(completed), HttpStatusCode.Conflict, "not_orphaned")
                    // A second finish is a no-op conflict, not a duplicate finalize job.
                    assertError(post(orphaned), HttpStatusCode.Conflict, "not_orphaned")
                    assertEquals(1, db.jobs.listBySession(orphaned).count { it.type == JobTypes.FINALIZE_RECORDING })
                    // The refused attempts left nothing behind.
                    assertTrue(db.jobs.listBySession(held).isEmpty())
                    assertEquals(RecordingStatus.RECORDING, checkNotNull(db.sessions.find(held)).status)
                    assertTrue(db.auditLogs.listBySession(orphaned).any { it.action == "recording.finish_requested" })
                    assertTrue(db.auditLogs.listBySession(held).none { it.action == "recording.finish_requested" })
                }
            }
        }
    }

    @Test
    fun `finish is refused across guilds, needs a session, and checks the origin`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val ours = db.guilds.upsert(602u, "Ours")
                val theirs = db.guilds.upsert(603u, "Theirs")
                val ourChannel = db.channels.upsert(ours.id, 702u, "voice")
                val theirChannel = db.channels.upsert(theirs.id, 703u, "voice")
                val oursOrphaned = db.sessions.create(ours.id, ourChannel.id).id
                db.sessions.transition(oursOrphaned, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                db.sessions.setStartedAt(oursOrphaned, java.time.Instant.now())
                val theirsOrphaned = db.sessions.create(theirs.id, theirChannel.id).id
                db.sessions.transition(theirsOrphaned, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                db.sessions.setStartedAt(theirsOrphaned, java.time.Instant.now())

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            auditSink = RepositoryAuditSink(db.auditLogs),
                            deletions = JobRecordingDeletionQueue(db.jobs),
                            requeues = JobRecordingRequeue(db.jobs),
                            signDownload = { _: ExportKey, _: Duration, _: Boolean -> "https://s3.example.test/signed" },
                        )
                    }
                    val bearer = tokens.issue("42", setOf(ours.id.toString()))

                    assertError(
                        client.post("/api/v1/recordings/$theirsOrphaned/finish") { bearerAuth(bearer) },
                        HttpStatusCode.NotFound, "not_found",
                    )
                    assertError(
                        client.post("/api/v1/recordings/$oursOrphaned/finish"),
                        HttpStatusCode.Unauthorized, "unauthorized",
                    )
                    val crossSite = client.post("/api/v1/recordings/$oursOrphaned/finish") {
                        bearerAuth(bearer)
                        header(HttpHeaders.Origin, "https://evil.example.test")
                    }
                    assertError(crossSite, HttpStatusCode.Forbidden, "forbidden")

                    // Nothing was finished by the refused attempts.
                    assertEquals(RecordingStatus.RECORDING, checkNotNull(db.sessions.find(oursOrphaned)).status)
                    assertEquals(RecordingStatus.RECORDING, checkNotNull(db.sessions.find(theirsOrphaned)).status)
                    assertTrue(db.jobs.listBySession(oursOrphaned).isEmpty())
                    assertTrue(db.auditLogs.listBySession(oursOrphaned).none { it.action == "recording.finish_requested" })
                }
            }
        }
    }
}
