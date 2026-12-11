package net.kigawa.vorelis.worker

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.kigawa.vorelis.metrics.MetricNames
import net.kigawa.vorelis.metrics.cachedGauge
import net.kigawa.vorelis.persistence.JobTypes
import java.time.Duration

/** Job types are a fixed set; anything else is reported as "unknown" to keep the tag low-cardinality. */
class WorkerMetrics(private val registry: MeterRegistry = SimpleMeterRegistry()) {
    private val knownTypes = setOf(
        JobTypes.UPLOAD_SEGMENT, JobTypes.FINALIZE_RECORDING, JobTypes.EXPORT_TRACK, JobTypes.MIX_AUDIO,
        JobTypes.TRANSCRIBE_AUDIO, JobTypes.GENERATE_SUMMARY, JobTypes.SEND_WEBHOOK, JobTypes.DELETE_RECORDING,
    )
    private val uploadFailures = Counter.builder(MetricNames.UPLOAD_FAILURES)
        .description("Segment upload jobs that failed").register(registry)

    init {
        // 0 で先に登録しておく。初回の恒久失敗を increase() で検知するため
        // （初回サンプルしか無いと rate/increase は 0 になる）。
        (knownTypes + "unknown").forEach { type ->
            Counter.builder(MetricNames.PERMANENT_JOB_FAILURES)
                .description("Jobs that failed permanently and will not be retried")
                .tag("type", type).register(registry)
            Counter.builder(MetricNames.JOBS_LEASE_LOST)
                .description("Running jobs that lost their lease and were cancelled mid-run")
                .tag("type", type).register(registry)
        }
    }

    private fun tag(type: String) = if (type in knownTypes) type else "unknown"

    /** Counts pending jobs in the database at most once per [ttl]. */
    fun registerPendingJobs(ttl: Duration = Duration.ofSeconds(10), count: () -> Long) {
        registry.cachedGauge(MetricNames.JOBS_PENDING, "Jobs waiting to run", ttl, count)
    }

    /**
     * RUNNING のまま [threshold] を超えて動いているジョブ数。
     * LLM/STT の上流が無応答になりハンドラが返らないケースを、完了イベント無しで検知する。
     */
    fun registerStaleRunningJobs(ttl: Duration = Duration.ofSeconds(30), count: () -> Long) {
        registry.cachedGauge(
            MetricNames.JOBS_RUNNING_STALE,
            "Jobs still RUNNING after the staleness threshold",
            ttl,
            count,
        )
    }

    /** 再試行されない失敗。録音のミックス・文字起こし・議事録が欠けるため、アラート対象にする。 */
    fun jobPermanentlyFailed(type: String) {
        Counter.builder(MetricNames.PERMANENT_JOB_FAILURES)
            .description("Jobs that failed permanently and will not be retried")
            .tag("type", tag(type)).register(registry).increment()
    }

    /** 実行中のジョブがリースを失い中断した回数。再試行されるが、頻発は DB 逼迫か横取りの合図。 */
    fun jobLeaseLost(type: String) {
        Counter.builder(MetricNames.JOBS_LEASE_LOST)
            .description("Running jobs that lost their lease and were cancelled mid-run")
            .tag("type", tag(type)).register(registry).increment()
    }

    /** 録音中のまま、チャンネルリースを持つ bot がいないセッション数。死んだ recorder の置き土産を検知する。 */
    fun registerOrphanedSessions(ttl: Duration = Duration.ofSeconds(30), count: () -> Long) {
        registry.cachedGauge(
            MetricNames.SESSIONS_ORPHANED,
            "Live sessions with no bot holding their channel lease",
            ttl,
            count,
        )
    }

    /** 終端状態なのに恒久失敗ジョブが残っているセッション数。成果物欠けは再投入しないと直らない。 */
    fun registerIncompleteSessions(ttl: Duration = Duration.ofSeconds(30), count: () -> Long) {
        registry.cachedGauge(
            MetricNames.SESSIONS_INCOMPLETE,
            "Terminal sessions with a permanently failed job and possibly missing artifacts",
            ttl,
            count,
        )
    }

    /** 完了済みなのに音声セグメントが無く、トラックはあるセッション数。取りこぼしは自然回復しない。 */
    fun registerSilentSessions(ttl: Duration = Duration.ofSeconds(30), count: () -> Long) {
        registry.cachedGauge(
            MetricNames.SESSIONS_SILENT,
            "Completed sessions with received tracks but no stored audio",
            ttl,
            count,
        )
    }

    /** FINALIZING/PROCESSING のまま処理ジョブが無いセッション数。クラッシュや finalize 失敗の取りこぼしを検知する。 */
    fun registerStuckProcessing(ttl: Duration = Duration.ofSeconds(30), count: () -> Long) {
        registry.cachedGauge(
            MetricNames.SESSIONS_STUCK_PROCESSING,
            "Sessions left in FINALIZING or PROCESSING without a queued job",
            ttl,
            count,
        )
    }

    fun jobFinished(type: String, success: Boolean, durationNanos: Long) {
        val type = tag(type)
        Timer.builder(MetricNames.JOB_DURATION).description("Job handler duration").tag("type", type)
            .register(registry).record(durationNanos, java.util.concurrent.TimeUnit.NANOSECONDS)
        Counter.builder(MetricNames.JOBS).description("Finished jobs").tag("type", type)
            .tag("result", if (success) "success" else "failure").register(registry).increment()
        if (!success && type == JobTypes.UPLOAD_SEGMENT) uploadFailures.increment()
    }
}
