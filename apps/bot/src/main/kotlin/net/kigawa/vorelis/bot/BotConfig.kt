package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.DatabaseConfig
import java.nio.file.Path

internal class BotConfig(
    val token: String,
    val guildId: ULong,
    val channelId: ULong,
    val database: DatabaseConfig,
    val spoolDir: Path,
    val segmentMillis: Long,
    val autoStart: Boolean = false,
) {
    companion object {
        /** Recording starts at launch only when explicitly enabled; commands are the default way to start. */
        internal fun parseAutoStart(value: String?): Boolean = when (value?.trim()?.lowercase()) {
            null, "", "false" -> false
            "true" -> true
            else -> throw IllegalArgumentException("VORELIS_AUTO_START must be true or false")
        }

        fun fromEnvironment(environment: Map<String, String> = System.getenv()): BotConfig {
            fun id(name: String): ULong {
                val value = environment[name]?.toULongOrNull()
                return requireNotNull(value?.takeIf { it > 0u }) { "$name must be a Discord ID" }
            }

            val segmentSeconds = environment["VORELIS_SEGMENT_SECONDS"] ?: "60"
            val seconds = requireNotNull(segmentSeconds.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }) {
                "VORELIS_SEGMENT_SECONDS must be a positive duration in seconds"
            }
            return BotConfig(
                requireNotNull(environment["VORELIS_TOKEN"]?.takeIf { it.isNotBlank() }) { "VORELIS_TOKEN must be set" },
                id("VORELIS_GUILD_ID"),
                id("VORELIS_CHANNEL_ID"),
                DatabaseConfig.fromEnvironment(environment),
                Path.of(environment["VORELIS_SPOOL_DIR"] ?: "./spool"),
                seconds * 1000,
                parseAutoStart(environment["VORELIS_AUTO_START"]),
            )
        }
    }
}
