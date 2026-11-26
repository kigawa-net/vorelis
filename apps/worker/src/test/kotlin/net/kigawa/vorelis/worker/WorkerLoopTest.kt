package net.kigawa.vorelis.worker

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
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
    fun `invalid upload payloads fail permanently`(@TempDir root: Path) = runBlocking {
        val storageConfig = S3StorageConfig("unused", "us-east-1")
        S3SegmentStorage.open(storageConfig).use { storage ->
            val handler = UploadSegmentHandler(LocalSpool(root), storage)
            for (payload in listOf("null", "{}", """{"objectKey":42}""", """{"objectKey":"invalid"}""")) {
                val job = job().copy(payload = Json.parseToJsonElement(payload))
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
