package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.DatabaseConfig
import java.nio.file.Path

internal class BotConfig(
    val token: String,
    /** 対象 Guild。null なら Bot が参加している全 Guild を扱う。 */
    val guildId: ULong?,
    /** 既定の VC。未設定なら /record start は実行者の参加している VC を使う。 */
    val channelId: ULong?,
    val database: DatabaseConfig,
    val spoolDir: Path,
    val segmentMillis: Long,
    val autoStart: Boolean = false,
    /** true なら全員同意とみなし、明示的に拒否した人だけ除外する。 */
    val consentDefaultGranted: Boolean = false,
    val reconnectAttempts: Int = ReconnectPolicy.DEFAULT_ATTEMPTS,
    val reconnectInitialMillis: Long = ReconnectPolicy.DEFAULT_INITIAL_MILLIS,
    val gapMinMillis: Long = DEFAULT_GAP_MIN_MILLIS,
    val sinkCapacity: Int = AsyncSegmentSink.DEFAULT_CAPACITY,
    val instanceId: String = defaultInstanceId(),
    val leaseTtlSeconds: Long = DEFAULT_LEASE_TTL_SECONDS,
    /** true なら VC のテキストチャットを読むため GUILD_MESSAGES / MESSAGE_CONTENT を要求する。 */
    val messageContentIntent: Boolean = false,
) {
    companion object {
        const val DEFAULT_LEASE_TTL_SECONDS = 30L

        /** Recording starts at launch only when explicitly enabled; commands are the default way to start. */
        internal fun parseConsentDefault(value: String?): Boolean = when (value?.trim()?.lowercase()) {
            null, "", "required" -> false
            "granted", "opt-out" -> true
            else -> throw IllegalArgumentException("VORELIS_CONSENT_DEFAULT must be required or granted")
        }

        internal fun parseAutoStart(value: String?): Boolean = when (value?.trim()?.lowercase()) {
            null, "", "false" -> false
            "true" -> true
            else -> throw IllegalArgumentException("VORELIS_AUTO_START must be true or false")
        }

        internal fun parseMessageContentIntent(value: String?): Boolean = when (value?.trim()?.lowercase()) {
            null, "", "false" -> false
            "true" -> true
            else -> throw IllegalArgumentException("VORELIS_MESSAGE_CONTENT_INTENT must be true or false")
        }

        fun fromEnvironment(environment: Map<String, String> = System.getenv()): BotConfig {
            fun id(name: String): ULong {
                val value = environment[name]?.toULongOrNull()
                return requireNotNull(value?.takeIf { it > 0u }) { "$name must be a Discord ID" }
            }

            /** 空文字と未設定は「既定なし」として扱う（VC はコマンド実行者から決める）。 */
            fun idOrNull(name: String): ULong? {
                val raw = environment[name]?.trim()
                if (raw.isNullOrEmpty()) return null
                return requireNotNull(raw.toULongOrNull()?.takeIf { it > 0u }) { "$name must be a Discord ID" }
            }

            val segmentSeconds = environment["VORELIS_SEGMENT_SECONDS"] ?: "60"
            val seconds = requireNotNull(segmentSeconds.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }) {
                "VORELIS_SEGMENT_SECONDS must be a positive duration in seconds"
            }
            val attempts = environment["VORELIS_RECONNECT_ATTEMPTS"]?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { n -> n in 0..1000 }) {
                    "VORELIS_RECONNECT_ATTEMPTS must be an integer from 0 to 1000"
                }
            } ?: ReconnectPolicy.DEFAULT_ATTEMPTS
            val initial = environment["VORELIS_RECONNECT_INITIAL_MS"]?.let {
                requireNotNull(it.toLongOrNull()?.takeIf { n -> n in 1..ReconnectPolicy.MAX_BACKOFF_MILLIS }) {
                    "VORELIS_RECONNECT_INITIAL_MS must be a positive number of milliseconds up to 60000"
                }
            } ?: ReconnectPolicy.DEFAULT_INITIAL_MILLIS
            val gapMin = environment["VORELIS_GAP_MIN_MILLIS"]?.let {
                requireNotNull(it.toLongOrNull()?.takeIf { n -> n in 0..3_600_000 }) {
                    "VORELIS_GAP_MIN_MILLIS must be a number of milliseconds from 0 to 3600000"
                }
            } ?: DEFAULT_GAP_MIN_MILLIS
            val sinkCapacity = environment["VORELIS_SPOOL_QUEUE"]?.let {
                requireNotNull(it.toIntOrNull()?.takeIf { n -> n in 1..100_000 }) {
                    "VORELIS_SPOOL_QUEUE must be an integer from 1 to 100000"
                }
            } ?: AsyncSegmentSink.DEFAULT_CAPACITY
            val instanceId = environment["VORELIS_INSTANCE_ID"]?.let {
                requireNotNull(it.trim().takeIf { id -> id.isNotEmpty() && id.length <= 200 }) {
                    "VORELIS_INSTANCE_ID must be 1 to 200 characters"
                }
            } ?: defaultInstanceId()
            val leaseTtl = environment["VORELIS_LEASE_TTL_SECONDS"]?.let {
                requireNotNull(it.toLongOrNull()?.takeIf { n -> n in 3..3600 }) {
                    "VORELIS_LEASE_TTL_SECONDS must be an integer from 3 to 3600"
                }
            } ?: DEFAULT_LEASE_TTL_SECONDS
            return BotConfig(
                requireNotNull(environment["VORELIS_TOKEN"]?.takeIf { it.isNotBlank() }) { "VORELIS_TOKEN must be set" },
                idOrNull("VORELIS_GUILD_ID"),
                idOrNull("VORELIS_CHANNEL_ID"),
                DatabaseConfig.fromEnvironment(environment),
                Path.of(environment["VORELIS_SPOOL_DIR"] ?: "./spool"),
                seconds * 1000,
                parseAutoStart(environment["VORELIS_AUTO_START"]),
                parseConsentDefault(environment["VORELIS_CONSENT_DEFAULT"]),
                attempts,
                initial,
                gapMin,
                sinkCapacity,
                instanceId,
                leaseTtl,
                parseMessageContentIntent(environment["VORELIS_MESSAGE_CONTENT_INTENT"]),
            )
        }
    }
}
