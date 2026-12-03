package net.kigawa.vorelis.worker

import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import net.kigawa.vorelis.summarization.LlmConfig
import net.kigawa.vorelis.transcription.TranscriberConfig
import net.kigawa.vorelis.webhook.WebhookConfig
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

data class WorkerLoopConfig(
    val owner: String,
    val parallelism: Int = 4,
    val leaseDuration: Duration = Duration.ofSeconds(30),
    val pollInterval: Duration = Duration.ofSeconds(1),
    val claimLimit: Int = 4,
    val shutdownTimeout: Duration = Duration.ofSeconds(30),
) {
    init {
        require(owner.isNotBlank() && owner.length <= 255) { "Invalid worker owner" }
        require(parallelism > 0 && claimLimit > 0) { "Parallelism and claim limit must be positive" }
        require(leaseDuration.toMillis() >= 3) { "Lease duration must be at least 3 ms" }
        require(pollInterval.toMillis() > 0 && shutdownTimeout.toMillis() > 0) {
            "Poll interval and shutdown timeout must be positive"
        }
    }
}

/** Retention is off unless [days] is positive; the sweeper then runs every [sweepInterval]. */
data class RetentionConfig(
    val days: Int = 0,
    val sweepInterval: Duration = Duration.ofSeconds(3600),
) {
    init {
        require(days in 0..MAX_DAYS) { "Invalid VORELIS_RETENTION_DAYS" }
        require(sweepInterval.toMillis() > 0) { "Invalid VORELIS_RETENTION_SWEEP_SECONDS" }
    }

    val enabled: Boolean get() = days > 0

    companion object {
        const val MAX_DAYS = 36_500
    }
}

class WorkerConfig(
    val database: DatabaseConfig,
    val storage: S3StorageConfig,
    val spoolDir: Path,
    val loop: WorkerLoopConfig,
    val transcription: TranscriberConfig? = null,
    val llm: LlmConfig? = null,
    val retention: RetentionConfig = RetentionConfig(),
    val webhook: WebhookConfig? = null,
    /** Transcribe each speaker's track separately instead of the mixed audio (VORELIS_STT_PER_TRACK). */
    val sttPerTrack: Boolean = false,
    /** Enqueue a live TRANSCRIBE_SEGMENT right after each upload (VORELIS_STT_LIVE_ENABLED). */
    val sttLiveEnabled: Boolean = false,
    /** Allow provisional GENERATE_SUMMARY runs while recording (VORELIS_SUMMARY_LIVE_ENABLED). */
    val summaryLiveEnabled: Boolean = false,
) {
    val summaryEnabled: Boolean get() = llm != null

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): WorkerConfig {
            fun <T : Any> read(name: String, default: T, parse: (String) -> T?): T =
                environment[name]?.let { requireNotNull(parse(it)) { "Invalid $name" } } ?: default

            val hostname = environment["HOSTNAME"]?.take(180) ?: "worker"
            val sttEnabled = read("VORELIS_STT_ENABLED", false, String::toBooleanStrictOrNull)
            val sttPerTrack = read("VORELIS_STT_PER_TRACK", false, String::toBooleanStrictOrNull)
            val summaryEnabled = read("VORELIS_SUMMARY_ENABLED", false, String::toBooleanStrictOrNull)
            // 既定は STT/要約の有効化に追従し、明示的に false で切れる。コスト増の入口なので既定のまま据え置かない。
            val sttLiveEnabled = read("VORELIS_STT_LIVE_ENABLED", sttEnabled, String::toBooleanStrictOrNull)
            val summaryLiveEnabled = read("VORELIS_SUMMARY_LIVE_ENABLED", summaryEnabled, String::toBooleanStrictOrNull)
            return WorkerConfig(
                llm = if (summaryEnabled) LlmConfig.fromEnvironment(environment) else null,
                transcription = if (sttEnabled) TranscriberConfig.fromEnvironment(environment) else null,
                database = DatabaseConfig.fromEnvironment(environment),
                storage = S3StorageConfig.fromEnvironment(environment),
                spoolDir = Path.of(environment["VORELIS_SPOOL_DIR"] ?: "./spool"),
                loop = WorkerLoopConfig(
                    owner = "$hostname-${ProcessHandle.current().pid()}-${UUID.randomUUID()}",
                    parallelism = read("VORELIS_WORKER_PARALLELISM", 4, String::toIntOrNull),
                    leaseDuration = Duration.ofMillis(read("VORELIS_WORKER_LEASE_MS", 30_000L, String::toLongOrNull)),
                    pollInterval = Duration.ofMillis(read("VORELIS_WORKER_POLL_MS", 1_000L, String::toLongOrNull)),
                    claimLimit = read("VORELIS_WORKER_CLAIM_LIMIT", 4, String::toIntOrNull),
                    shutdownTimeout = Duration.ofMillis(
                        read("VORELIS_WORKER_SHUTDOWN_MS", 30_000L, String::toLongOrNull),
                    ),
                ),
                webhook = WebhookConfig.fromEnvironment(environment),
                sttPerTrack = sttPerTrack,
                sttLiveEnabled = sttLiveEnabled && sttEnabled,
                summaryLiveEnabled = summaryLiveEnabled && summaryEnabled,
                retention = RetentionConfig(
                    days = read("VORELIS_RETENTION_DAYS", 0, String::toIntOrNull),
                    sweepInterval = Duration.ofSeconds(
                        read("VORELIS_RETENTION_SWEEP_SECONDS", 3600L, String::toLongOrNull),
                    ),
                ),
            )
        }
    }
}
