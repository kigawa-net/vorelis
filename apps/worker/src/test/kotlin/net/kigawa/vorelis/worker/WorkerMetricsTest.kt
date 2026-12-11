package net.kigawa.vorelis.worker

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class WorkerMetricsTest {
    private val registry = SimpleMeterRegistry()
    private val config = WorkerLoopConfig(owner = "test-worker", parallelism = 1)

    private class OneJobQueue(private val job: Job, private val onClaim: () -> Unit) : JobLeaseQueue {
        private val claims = AtomicInteger()
        override fun claim(owner: String, leaseDuration: Duration, limit: Int): List<Job> {
            onClaim()
            return if (claims.incrementAndGet() == 1) listOf(job) else emptyList()
        }

        override fun renewLease(job: Job, duration: Duration) = true
        override fun complete(job: Job) = true
        override fun fail(job: Job, error: String) = true
        override fun failPermanently(job: Job, error: String) = true
    }

    private fun job(type: String): Job {
        val id = UUID.randomUUID()
        return Job(id, type, JsonNull, id.toString(), JobStatus.RUNNING, Instant.EPOCH, config.owner, Instant.MAX, 1, 5, null)
    }

    private fun run(type: String, handlerType: String, action: suspend () -> Unit) = runBlocking {
        lateinit var loop: WorkerLoop
        val handler = object : JobHandler {
            override val type = handlerType
            override suspend fun handle(job: Job) = action()
        }
        loop = WorkerLoop(OneJobQueue(job(type)) { loop.requestShutdown() }, listOf(handler), config, WorkerMetrics(registry))
        withTimeout(10_000) { loop.run() }
    }

    private fun count(type: String, result: String) =
        registry.find("vorelis.jobs").tags("type", type, "result", result).counter()?.count()

    @Test
    fun `successful jobs record duration by type and a success counter`() {
        run(JobTypes.MIX_AUDIO, JobTypes.MIX_AUDIO) { }
        assertEquals(1L, registry.get("vorelis.job.duration").tag("type", JobTypes.MIX_AUDIO).timer().count())
        assertEquals(1.0, count(JobTypes.MIX_AUDIO, "success"))
        assertNull(count(JobTypes.MIX_AUDIO, "failure"))
        assertEquals(0.0, registry.get("vorelis.upload.failures").counter().count())
    }

    @Test
    fun `failed upload jobs count as failures and upload failures`() {
        run(JobTypes.UPLOAD_SEGMENT, JobTypes.UPLOAD_SEGMENT) { error("boom") }
        assertEquals(1.0, count(JobTypes.UPLOAD_SEGMENT, "failure"))
        assertEquals(1.0, registry.get("vorelis.upload.failures").counter().count())
        assertEquals(1L, registry.get("vorelis.job.duration").tag("type", JobTypes.UPLOAD_SEGMENT).timer().count())
    }

    @Test
    fun `unsupported job types are tagged unknown rather than with the raw type`() {
        run("ARBITRARY_TYPE_123", JobTypes.MIX_AUDIO) { }
        assertEquals(1.0, count("unknown", "failure"))
        assertNull(registry.find("vorelis.jobs").tag("type", "ARBITRARY_TYPE_123").counter())
    }

    @Test
    fun `permanent failure counters exist at zero so the first failure is detectable`() {
        // increase() は 2 サンプル必要なので、0 の系列を先に作っておく。
        WorkerMetrics(registry)
        assertEquals(
            0.0,
            registry.get("vorelis.jobs.permanent.failures").tag("type", JobTypes.MIX_AUDIO).counter().count(),
        )
    }

    @Test
    fun `permanent failures are counted by type`() {
        // ハンドラが無い = 恒久失敗。再試行では直らないので別カウンタで数える。
        run(JobTypes.MIX_AUDIO, JobTypes.TRANSCRIBE_AUDIO) { }
        assertEquals(
            1.0,
            registry.get("vorelis.jobs.permanent.failures").tag("type", JobTypes.MIX_AUDIO).counter().count(),
        )
        assertEquals(
            0.0,
            registry.find("vorelis.jobs.permanent.failures").tag("type", JobTypes.TRANSCRIBE_AUDIO).counter()?.count() ?: 0.0,
        )
    }

    @Test
    fun `lost leases are counted by type`() = runBlocking {
        lateinit var loop: WorkerLoop
        val short = config.copy(leaseDuration = Duration.ofMillis(30))
        val queue = object : JobLeaseQueue {
            private val claims = AtomicInteger()
            override fun claim(owner: String, leaseDuration: Duration, limit: Int): List<Job> {
                loop.requestShutdown()
                return if (claims.incrementAndGet() == 1) listOf(job(JobTypes.UPLOAD_SEGMENT)) else emptyList()
            }
            override fun renewLease(job: Job, duration: Duration) = false
            override fun complete(job: Job) = true
            override fun fail(job: Job, error: String) = true
            override fun failPermanently(job: Job, error: String) = true
        }
        val handler = object : JobHandler {
            override val type = JobTypes.UPLOAD_SEGMENT
            override suspend fun handle(job: Job) = kotlinx.coroutines.delay(200)
        }
        loop = WorkerLoop(queue, listOf(handler), short, WorkerMetrics(registry))
        assertEquals(
            0.0,
            registry.get("vorelis.jobs.lease.lost").tag("type", JobTypes.UPLOAD_SEGMENT).counter().count(),
        )
        withTimeout(10_000) { loop.run() }
        assertEquals(
            1.0,
            registry.get("vorelis.jobs.lease.lost").tag("type", JobTypes.UPLOAD_SEGMENT).counter().count(),
        )
    }

    @Test
    fun `stuck processing gauge is cached between reads`() {
        var calls = 0
        WorkerMetrics(registry).registerStuckProcessing(Duration.ofMinutes(1)) { ++calls * 2L }
        val gauge = registry.get("vorelis.sessions.stuck.processing").gauge()
        assertEquals(2.0, gauge.value())
        assertEquals(2.0, gauge.value())
        assertEquals(1, calls)
    }

    @Test
    fun `orphaned sessions gauge is cached between reads`() {
        var calls = 0
        WorkerMetrics(registry).registerOrphanedSessions(Duration.ofMinutes(1)) { ++calls * 3L }
        val gauge = registry.get("vorelis.sessions.orphaned").gauge()
        assertEquals(3.0, gauge.value())
        assertEquals(3.0, gauge.value())
        assertEquals(1, calls)
    }

    @Test
    fun `pending jobs gauge is cached between reads`() {
        var calls = 0
        WorkerMetrics(registry).registerPendingJobs(Duration.ofMinutes(1)) { ++calls * 5L }
        val gauge = registry.get("vorelis.jobs.pending").gauge()
        assertEquals(5.0, gauge.value())
        assertEquals(5.0, gauge.value())
        assertEquals(1, calls)
    }
}
