package net.kigawa.vorelis.worker

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import net.kigawa.vorelis.observability.Tracing
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class WorkerTracingTest {
    private val config = WorkerLoopConfig(owner = "test-worker", parallelism = 1)

    private fun job(type: String = JobTypes.UPLOAD_SEGMENT, attempts: Int = 2): Job {
        val id = UUID.randomUUID()
        return Job(id, type, JsonNull, id.toString(), JobStatus.RUNNING, Instant.EPOCH, config.owner, Instant.MAX, attempts, 5, null)
    }

    private class Queue(private val job: Job) : JobLeaseQueue {
        val claims = AtomicInteger()
        var afterClaim: () -> Unit = {}
        override fun claim(owner: String, leaseDuration: Duration, limit: Int): List<Job> {
            val count = claims.incrementAndGet()
            afterClaim()
            return if (count == 1) listOf(job) else emptyList()
        }
        override fun renewLease(job: Job, duration: Duration) = true
        override fun complete(job: Job) = true
        override fun fail(job: Job, error: String) = true
        override fun failPermanently(job: Job, error: String) = true
    }

    private fun runJob(job: Job, handler: JobHandler?): InMemorySpanExporter {
        val exporter = InMemorySpanExporter.create()
        val tracing = Tracing.forExporter(exporter, "vorelis-worker")
        runBlocking {
            val queue = Queue(job)
            val loop = WorkerLoop(queue, listOfNotNull(handler), config, tracer = tracing.tracer)
            queue.afterClaim = loop::requestShutdown
            withTimeout(10_000) { loop.run() }
        }
        return exporter
    }

    private fun handler(action: suspend (Job) -> Unit) = object : JobHandler {
        override val type = JobTypes.UPLOAD_SEGMENT
        override suspend fun handle(job: Job) = action(job)
    }

    private fun io.opentelemetry.sdk.trace.data.SpanData.outcome() = attributes.get(AttributeKey.stringKey("outcome"))

    @Test
    fun `successful job produces a span with type attempt and outcome`() {
        val span = runJob(job(), handler { }).finishedSpanItems.single()
        assertEquals("job ${JobTypes.UPLOAD_SEGMENT}", span.name)
        assertEquals(JobTypes.UPLOAD_SEGMENT, span.attributes.get(AttributeKey.stringKey("job.type")))
        assertEquals(2L, span.attributes.get(AttributeKey.longKey("job.attempt")))
        assertEquals("success", span.outcome())
        // The job id is never recorded.
        assertTrue(span.attributes.asMap().keys.none { it.key.contains("id") })
    }

    @Test
    fun `failing job is a failure and unknown type is a permanent failure`() {
        assertEquals("failure", runJob(job(), handler { error("boom") }).finishedSpanItems.single().outcome())
        assertEquals("permanent_failure", runJob(job(JobTypes.MIX_AUDIO), handler { }).finishedSpanItems.single().outcome())
        assertEquals("permanent_failure",
            runJob(job(), handler { throw InvalidJobPayloadException() }).finishedSpanItems.single().outcome())
    }
}
