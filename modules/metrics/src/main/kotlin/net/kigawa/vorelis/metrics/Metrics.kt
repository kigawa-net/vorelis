package net.kigawa.vorelis.metrics

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics
import io.micrometer.core.instrument.binder.system.ProcessorMetrics
import io.micrometer.core.instrument.binder.system.UptimeMetrics
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.security.MessageDigest
import java.time.Duration

/** Metric names. Tags must stay low-cardinality: never guild, session or user IDs or raw paths. */
object MetricNames {
    const val ACTIVE_SESSIONS = "vorelis.active.sessions"
    const val VOICE_CONNECTIONS = "vorelis.voice.connections"
    const val AUDIO_PACKETS = "vorelis.audio.packets"
    const val AUDIO_PACKETS_DROPPED = "vorelis.audio.packets.dropped"
    const val AUDIO_PACKET_LOSS = "vorelis.audio.packet.loss"
    const val RECORDING_BUFFER_USAGE_RATIO = "vorelis.recording.buffer.usage.ratio"
    const val SPOOL_BYTES = "vorelis.spool.bytes"
    const val SEGMENTS_SKIPPED = "vorelis.segments.skipped"
    const val LEASE_RENEW_FAILURES = "vorelis.lease.renew.failures"
    const val UPLOAD_FAILURES = "vorelis.upload.failures"
    const val JOBS_PENDING = "vorelis.jobs.pending"
    const val JOBS_RUNNING_STALE = "vorelis.jobs.running.stale"
    const val SESSIONS_STUCK_PROCESSING = "vorelis.sessions.stuck.processing"
    const val SESSIONS_ORPHANED = "vorelis.sessions.orphaned"
    const val SESSIONS_SILENT = "vorelis.sessions.silent"
    const val SESSIONS_INCOMPLETE = "vorelis.sessions.incomplete"
    const val JOBS = "vorelis.jobs"
    const val JOBS_LEASE_LOST = "vorelis.jobs.lease.lost"
    const val PERMANENT_JOB_FAILURES = "vorelis.jobs.permanent.failures"
    const val JOB_DURATION = "vorelis.job.duration"
    const val VOICE_RECONNECTS = "vorelis.voice.reconnects"
    const val VOICE_CONNECT_FAILURES = "vorelis.voice.connect.failures"
}

/** A Prometheus registry that also exports basic JVM and process metrics. */
fun newPrometheusRegistry(): PrometheusMeterRegistry {
    val registry = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
    // The default "address" tag comes from the client-controlled Host header, so drop it.
    // Filters must be configured before the first meter is registered (the JVM binders below).
    registry.config().meterFilter(MeterFilter.ignoreTags("address"))
    JvmMemoryMetrics().bindTo(registry)
    JvmThreadMetrics().bindTo(registry)
    ClassLoaderMetrics().bindTo(registry)
    ProcessorMetrics().bindTo(registry)
    UptimeMetrics().bindTo(registry)
    return registry
}

/** Caches [load] for [ttl] so that frequent scrapes do not hit the source each time. A failed load keeps the last value. */
class TtlCachedValue(
    private val ttl: Duration,
    private val clock: () -> Long = System::nanoTime,
    private val load: () -> Long,
) {
    private var value = Double.NaN
    private var loadedAt = 0L
    private var loaded = false

    @Synchronized
    fun get(): Double {
        val now = clock()
        if (!loaded || now - loadedAt >= ttl.toNanos()) {
            try {
                value = load().toDouble()
            } catch (_: Exception) {
                // Keep the previous value (NaN until the first success).
            }
            loaded = true
            loadedAt = now
        }
        return value
    }
}

fun MeterRegistry.cachedGauge(name: String, description: String, ttl: Duration, load: () -> Long): TtlCachedValue {
    val cache = TtlCachedValue(ttl, load = load)
    Gauge.builder(name, cache) { it.get() }.description(description).strongReference(true).register(this)
    return cache
}

/** Returns true when the presented credential matches [token]; accepts the Bearer or X-Metrics-Token credential. */
fun isAuthorizedMetricsRequest(token: String, authorization: String?, metricsToken: String?): Boolean {
    val presented = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7) ?: metricsToken
    return presented != null &&
        MessageDigest.isEqual(presented.encodeToByteArray(), token.encodeToByteArray())
}
