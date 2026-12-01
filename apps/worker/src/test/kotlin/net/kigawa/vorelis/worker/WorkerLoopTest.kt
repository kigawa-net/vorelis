package net.kigawa.vorelis.worker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

class WorkerLoopTest {
    private val config = WorkerLoopConfig(owner = "test-worker", parallelism = 1)

    @Test
    fun `successful handler completes its job`() = runBlocking {
        val job = job()
        val queue = FakeQueue(job)
        runOneClaim(queue, handler { assertEquals(job, it) })
        assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
    }

    @Test
    fun `handler failure schedules a retry without recording its message`() = runBlocking {
        val job = job()
        val queue = FakeQueue(job)
        runOneClaim(queue, handler { error("sensitive details") })
        assertEquals(
            listOf(Settlement(job.id, JobStatus.PENDING, "Job handler failed (IllegalStateException)")),
            queue.settlements.toList(),
        )
    }

    @Test
    fun `unknown job type fails permanently`() = runBlocking {
        val job = job(JobTypes.MIX_AUDIO)
        val queue = FakeQueue(job)
        runOneClaim(queue, handler { error("Unexpected dispatch") })
        assertEquals(listOf(Settlement(job.id, JobStatus.FAILED, "Unsupported job type")), queue.settlements.toList())
    }

    @Test
    fun `invalid recording payloads fail permanently for both job types`() = runBlocking {
        val handlers = listOf(
            FinalizeRecordingHandler({ error("Unexpected session lookup") }, { error("Unexpected transition") },
                { _, _ -> error("Unexpected enqueue") }),
            MixAudioHandler({ error("Unexpected session lookup") }, { error("Unexpected transition") },
                { error("Unexpected mix") }),
        )
        for (handler in handlers) {
            for (payload in listOf("null", "[]", "{}", """{"sessionId":42}""", """{"sessionId":null}""",
                """{"sessionId":"invalid"}""", """{"sessionId":"1-1-1-1-1"}""")) {
                val job = job(handler.type).copy(payload = Json.parseToJsonElement(payload))
                val queue = FakeQueue(job)
                runOneClaim(queue, handler)
                assertEquals(
                    listOf(Settlement(job.id, JobStatus.FAILED, "Invalid job payload")),
                    queue.settlements.toList(),
                )
            }
        }
    }

    @Test
    fun `missing recording sessions fail permanently for both job types`() = runBlocking {
        val handlers = listOf(
            FinalizeRecordingHandler({ null }, { error("Unexpected transition") }, { _, _ -> error("Unexpected enqueue") }),
            MixAudioHandler({ null }, { error("Unexpected transition") }, { error("Unexpected mix") }),
        )
        for (handler in handlers) {
            val job = recordingJob(handler.type, UUID.randomUUID())
            val queue = FakeQueue(job)
            runOneClaim(queue, handler)
            assertEquals(
                listOf(Settlement(job.id, JobStatus.FAILED, "Recording session not found")),
                queue.settlements.toList(),
            )
        }
    }

    @Test
    fun `completed recording sessions acknowledge both jobs without side effects`() = runBlocking {
        val session = recordingSession(RecordingStatus.COMPLETED)
        val handlers = listOf(
            FinalizeRecordingHandler({ session }, { error("Unexpected transition") }, { _, _ -> error("Unexpected enqueue") }),
            MixAudioHandler({ session }, { error("Unexpected transition") }, { error("Unexpected mix") }),
        )
        for (handler in handlers) {
            val job = recordingJob(handler.type, session.id)
            val queue = FakeQueue(job)
            runOneClaim(queue, handler)
            assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
        }
    }

    @Test
    fun `finalize replay queues a mix after the processing transition has already committed`() = runBlocking {
        val session = recordingSession(RecordingStatus.PROCESSING)
        val job = recordingJob(JobTypes.FINALIZE_RECORDING, session.id)
        val queue = FakeQueue(job)
        val enqueued = mutableListOf<Pair<UUID, kotlinx.serialization.json.JsonElement>>()
        val handler = FinalizeRecordingHandler(
            { session }, { error("Unexpected transition") },
            enqueueMix = { id, payload -> enqueued.add(id to payload) },
        )
        runOneClaim(queue, handler)
        assertEquals(listOf(session.id to job.payload), enqueued)
        assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
    }

    @Test
    fun `a silent mix is reported to the completion transition`() = runBlocking {
        val session = recordingSession(RecordingStatus.PROCESSING)
        val job = recordingJob(JobTypes.MIX_AUDIO, session.id)
        val queue = FakeQueue(job)
        var silentFlag: Boolean? = null
        val handler = MixAudioHandler(
            { session },
            { _, silent -> silentFlag = silent; true },
            { true },
            {},
        )
        runOneClaim(queue, handler)
        assertEquals(true, silentFlag)
        assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
    }

    @Test
    fun `mix succeeds if another worker completed the session before its transition`() = runBlocking {
        var session = recordingSession(RecordingStatus.PROCESSING)
        val job = recordingJob(JobTypes.MIX_AUDIO, session.id)
        val queue = FakeQueue(job)
        val handler = MixAudioHandler({ session }, { false }) {
            assertEquals(session, it)
            session = session.copy(status = RecordingStatus.COMPLETED)
        }
        runOneClaim(queue, handler)
        assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
    }

    @Test
    fun `shutdown stops claiming and waits for active work to complete`() = runBlocking {
        withTimeout(10_000) {
            val job = job()
            val queue = FakeQueue(job)
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val loop = WorkerLoop(queue, listOf(handler {
                started.complete(Unit)
                finish.await()
            }), config)
            val running = launch { loop.run() }

            started.await()
            loop.requestShutdown()
            assertFalse(running.isCompleted)
            assertTrue(queue.settlements.isEmpty())
            finish.complete(Unit)
            running.join()

            assertEquals(1, queue.claims.get())
            assertEquals(listOf(Settlement(job.id, JobStatus.COMPLETED)), queue.settlements.toList())
        }
    }

    @Test
    fun `lost lease cancels the handler and leaves the job for another worker`() = runBlocking {
        val job = job()
        val queue = FakeQueue(job)
        val handlerStopped = CompletableDeferred<Unit>()
        queue.renew = { claimed, duration ->
            assertEquals(job, claimed)
            assertEquals(Duration.ofMillis(300), duration)
            false
        }
        runOneClaim(queue, handler {
            try {
                awaitCancellation()
            } finally {
                handlerStopped.complete(Unit)
            }
        }, config.copy(leaseDuration = Duration.ofMillis(300)))

        assertTrue(handlerStopped.isCompleted)
        assertTrue(queue.settlements.isEmpty())
    }

    @Test
    fun `shutdown timeout cancels unfinished work without settling the job`() = runBlocking {
        withTimeout(10_000) {
            val queue = FakeQueue(job())
            val started = CompletableDeferred<Unit>()
            val handlerStopped = CompletableDeferred<Unit>()
            val loop = WorkerLoop(queue, listOf(handler {
                try {
                    started.complete(Unit)
                    awaitCancellation()
                } finally {
                    handlerStopped.complete(Unit)
                }
            }), config.copy(shutdownTimeout = Duration.ofMillis(100)))
            val running = launch { loop.run() }
            started.await()
            loop.requestShutdown()
            running.join()

            assertTrue(handlerStopped.isCompleted)
            assertEquals(1, queue.claims.get())
            assertTrue(queue.settlements.isEmpty())
        }
    }

    private suspend fun runOneClaim(queue: FakeQueue, handler: JobHandler, loopConfig: WorkerLoopConfig = config) {
        val loop = WorkerLoop(queue, listOf(handler), loopConfig)
        queue.afterClaim = loop::requestShutdown
        withTimeout(10_000) { loop.run() }
    }

    private fun handler(action: suspend (Job) -> Unit): JobHandler = object : JobHandler {
        override val type = JobTypes.UPLOAD_SEGMENT
        override suspend fun handle(job: Job) = action(job)
    }

    private fun job(type: String = JobTypes.UPLOAD_SEGMENT): Job {
        val id = UUID.randomUUID()
        return Job(
            id, type, JsonNull, id.toString(), JobStatus.RUNNING, Instant.EPOCH,
            config.owner, Instant.MAX, 1, 5, null,
        )
    }

    private fun recordingSession(status: RecordingStatus) =
        RecordingSession(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), status, Instant.EPOCH, null, null)

    private fun recordingJob(type: String, sessionId: UUID) = job(type).copy(
        payload = buildJsonObject { put("sessionId", JsonPrimitive(sessionId.toString())) },
    )

    private data class Settlement(val id: UUID, val status: JobStatus, val error: String? = null)

    private class FakeQueue(private val job: Job) : JobLeaseQueue {
        val claims = AtomicInteger()
        val settlements = ConcurrentLinkedQueue<Settlement>()
        var afterClaim: () -> Unit = {}
        var renew: (Job, Duration) -> Boolean = { _, _ -> true }

        override fun claim(owner: String, leaseDuration: Duration, limit: Int): List<Job> {
            val count = claims.incrementAndGet()
            afterClaim()
            return if (count == 1) listOf(job) else emptyList()
        }

        override fun renewLease(job: Job, duration: Duration) = renew(job, duration)
        override fun complete(job: Job) = settlements.add(Settlement(job.id, JobStatus.COMPLETED))
        override fun fail(job: Job, error: String) = settlements.add(Settlement(job.id, JobStatus.PENDING, error))
        override fun failPermanently(job: Job, error: String) =
            settlements.add(Settlement(job.id, JobStatus.FAILED, error))
    }
}
