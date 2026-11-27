package net.kigawa.vorelis.api

import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.kigawa.vorelis.metrics.MetricNames
import net.kigawa.vorelis.metrics.cachedGauge
import java.time.Duration

/**
 * [token] null disables GET /metrics (404). HTTP metrics use Ktor's route templates
 * (e.g. /api/v1/recordings/{id}), so raw IDs never become tag values.
 */
internal class ApiMetrics(
    val registry: MeterRegistry = SimpleMeterRegistry(),
    val token: String? = null,
) {
    /** Pending jobs are counted in the database at most once per [ttl], regardless of scrape frequency. */
    fun registerPendingJobs(ttl: Duration = Duration.ofSeconds(10), count: () -> Long) {
        registry.cachedGauge(MetricNames.JOBS_PENDING, "Jobs waiting to run", ttl, count)
    }
}
