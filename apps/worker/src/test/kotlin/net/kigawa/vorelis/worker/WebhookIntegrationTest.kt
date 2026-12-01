package net.kigawa.vorelis.worker

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.webhook.WebhookConfig
import net.kigawa.vorelis.webhook.WebhookEvents
import net.kigawa.vorelis.webhook.WebhookSender
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Duration
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WebhookIntegrationTest {
    private val mariaDb = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private val secret = "integration-secret-0123456789abcdef"
    private val start = Instant.parse("2026-01-02T03:04:05Z")
    private lateinit var persistence: MariaDbPersistence

    @BeforeAll
    fun startContainer() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        mariaDb.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password),
        )
    }

    @AfterAll
    fun stopContainer() {
        try {
            if (::persistence.isInitialized) persistence.close()
        } finally {
            mariaDb.stop()
        }
    }

    @Test
    fun `mix completion enqueues one webhook job that delivers a signed body`() = runBlocking {
        val session = processingSession(701u)
        val enqueued = mutableSetOf<UUID>()
        val mix = MixAudioHandler(
            persistence.sessions::find,
            { id, _ -> persistence.completeMix(id, false) },
            { persistence.exports.register(it.id, "ogg", "701/1701/${it.id}/mixed.ogg", 1234); false },
            { id -> enqueued += enqueueCompleted(id).id },
        )
        val mixJob = enqueue(JobTypes.MIX_AUDIO, session)
        mix.handle(mixJob)
        mix.handle(mixJob) // a retry after completion must not create a second webhook job
        assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(session)?.status)

        val webhookJob = enqueueCompleted(session)
        assertEquals(setOf(webhookJob.id), enqueued)

        TestWebhookReceiver().use { receiver ->
            WebhookSender(WebhookConfig(receiver.url, secret)).use { sender ->
                SendWebhookHandler(persistence, sender).handle(webhookJob)
            }
            val request = receiver.requests.single()
            val timestamp = request.headers.getValue("x-vorelis-timestamp")
            assertEquals(
                "sha256=${WebhookSender.sign(secret, timestamp, request.body)}",
                request.headers["x-vorelis-signature"],
            )
            assertEquals("recording.completed", request.headers["x-vorelis-event"])
            assertEquals(webhookJob.id.toString(), request.headers["x-vorelis-delivery"])
            assertEquals("application/json", request.headers["content-type"]?.substringBefore(';'))

            val body = Json.parseToJsonElement(request.body).jsonObject
            assertEquals("recording.completed", body.getValue("event").jsonPrimitive.content)
            assertEquals(webhookJob.id.toString(), body.getValue("deliveryId").jsonPrimitive.content)
            Instant.parse(body.getValue("sentAt").jsonPrimitive.content)
            val recording = body.getValue("recording").jsonObject
            assertEquals(session.toString(), recording.getValue("id").jsonPrimitive.content)
            assertEquals("701", recording.getValue("guildId").jsonPrimitive.content)
            assertEquals("1701", recording.getValue("channelId").jsonPrimitive.content)
            assertEquals("COMPLETED", recording.getValue("status").jsonPrimitive.content)
            assertEquals(start.toString(), recording.getValue("startedAt").jsonPrimitive.content)
            assertEquals(start.plusSeconds(90).toString(), recording.getValue("endedAt").jsonPrimitive.content)
            assertEquals(2, recording.getValue("participantCount").jsonPrimitive.long)
            assertEquals(90, recording.getValue("durationSeconds").jsonPrimitive.long)
            val export = recording.getValue("exports").jsonArray.single().jsonObject
            assertEquals("ogg", export.getValue("format").jsonPrimitive.content)
            assertEquals(1234, export.getValue("bytes").jsonPrimitive.long)
            assertTrue(recording.getValue("hasTranscript").jsonPrimitive.boolean)
            assertFalse(recording.getValue("hasSummary").jsonPrimitive.boolean)
            // No user IDs or audio location in the payload.
            assertFalse(request.body.contains("mixed.ogg"))
            assertFalse(request.body.contains("9001"))
        }
    }

    @Test
    fun `the worker loop retries 5xx and fails 4xx permanently`() = runBlocking {
        val session = processingSession(702u)
        persistence.sessions.transition(session, RecordingStatus.PROCESSING, RecordingStatus.COMPLETED)
        TestWebhookReceiver(status = 503).use { receiver ->
            WebhookSender(WebhookConfig(receiver.url, secret)).use { sender ->
                val job = enqueueCompleted(session)
                runLoopUntil(sender, job) { it.attempts >= 1 && it.status == JobStatus.PENDING }
                assertEquals(1, receiver.deliveries(job).size)
                assertEquals(JobStatus.PENDING, persistence.jobs.find(job.id)?.status)

                val rejected = enqueue(JobTypes.SEND_WEBHOOK, session, "rejected", WebhookEvents.RECORDING_COMPLETED)
                receiver.status = 400
                runLoopUntil(sender, rejected) { it.status == JobStatus.FAILED }
                val failed = checkNotNull(persistence.jobs.find(rejected.id))
                assertEquals(1, failed.attempts)
                assertTrue(failed.lastError!!.contains("400"))
                assertFalse(failed.lastError!!.contains(secret))
            }
        }
    }

    @Test
    fun `a webhook for a deleted session fails permanently without sending`() = runBlocking {
        val session = processingSession(703u)
        persistence.recordingDeletions.deleteSession(session)
        TestWebhookReceiver().use { receiver ->
            WebhookSender(WebhookConfig(receiver.url, secret)).use { sender ->
                val job = enqueueCompleted(session)
                runLoopUntil(sender, job) { it.status == JobStatus.FAILED }
                assertTrue(receiver.deliveries(job).isEmpty())
            }
        }
    }

    // The loop also drains jobs left pending by other tests in this class; look at this job's deliveries only.
    private fun TestWebhookReceiver.deliveries(job: Job) =
        requests.filter { it.headers["x-vorelis-delivery"] == job.id.toString() }

    private suspend fun runLoopUntil(sender: WebhookSender, job: Job, done: (Job) -> Boolean) {
        val loop = WorkerLoop(
            persistence.jobs,
            listOf(SendWebhookHandler(persistence, sender)),
            WorkerLoopConfig(owner = "webhook-test", pollInterval = Duration.ofMillis(20)),
        )
        kotlinx.coroutines.coroutineScope {
            val running = launch { loop.run() }
            try {
                withTimeout(20_000) {
                    while (!done(checkNotNull(persistence.jobs.find(job.id)))) delay(20)
                }
            } finally {
                loop.requestShutdown()
                running.join()
            }
        }
    }

    private fun processingSession(discordGuild: ULong): UUID {
        val guild = persistence.guilds.upsert(discordGuild, "Guild $discordGuild")
        val channel = persistence.channels.upsert(guild.id, discordGuild + 1000u, "Channel")
        val session = persistence.sessions.create(guild.id, channel.id).id
        persistence.sessions.setStartedAt(session, start)
        persistence.sessions.setEndedAt(session, start.plusSeconds(90))
        persistence.sessions.transition(session, RecordingStatus.IDLE, RecordingStatus.PROCESSING)
        persistence.participants.join(session, 9001u, start)
        persistence.participants.join(session, 9002u, start)
        persistence.transcripts.save(session, "ja", "model", "text", 1.0, emptyList())
        return session
    }

    private fun enqueueCompleted(session: UUID): Job = enqueue(
        JobTypes.SEND_WEBHOOK, session, SendWebhookHandler.idempotencyKey(WebhookEvents.RECORDING_COMPLETED, session),
        WebhookEvents.RECORDING_COMPLETED,
    )

    private fun enqueue(type: String, session: UUID, key: String = "$type:$session", event: String? = null): Job =
        persistence.jobs.enqueue(
            type,
            kotlinx.serialization.json.buildJsonObject {
                put("sessionId", session.toString())
                event?.let { put("event", it) }
            },
            key,
            runAt = Instant.EPOCH,
            sessionId = session,
        )
}
