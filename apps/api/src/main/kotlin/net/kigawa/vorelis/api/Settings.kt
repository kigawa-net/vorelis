package net.kigawa.vorelis.api

import kotlinx.serialization.Serializable

@Serializable
data class RetentionSettings(val enabled: Boolean, val days: Int, val sweepSeconds: Int)

@Serializable
data class FeatureSettings(val enabled: Boolean)

@Serializable
data class WebhookSettings(val configured: Boolean)

/** Unset values are null: the bot applies its own default, which the API cannot know. */
@Serializable
data class RecordingSettings(val segmentSeconds: Int?, val reconnectAttempts: Int?, val gapMinMillis: Int?)

/**
 * Read-only view of the server configuration as seen by the API process.
 * It only carries flags and numbers; URLs, secrets and API keys are never copied into it.
 */
@Serializable
data class SettingsResponse(
    val version: String,
    val retention: RetentionSettings,
    val stt: FeatureSettings,
    val summary: FeatureSettings,
    val webhook: WebhookSettings,
    val metrics: FeatureSettings,
    val recording: RecordingSettings,
) {
    companion object {
        const val DEV_VERSION = "0.0.0-dev"

        /** Lenient on purpose: a malformed value falls back to its default instead of failing the page. */
        fun fromEnvironment(env: Map<String, String>, version: String = DEV_VERSION): SettingsResponse {
            fun text(name: String) = env[name]?.trim()?.takeIf { it.isNotEmpty() }
            fun int(name: String, range: IntRange) = text(name)?.toIntOrNull()?.takeIf { it in range }
            fun flag(name: String) = text(name)?.toBooleanStrictOrNull() ?: false

            val days = int("VORELIS_RETENTION_DAYS", 0..36_500) ?: 0
            return SettingsResponse(
                version = version,
                retention = RetentionSettings(days > 0, days, int("VORELIS_RETENTION_SWEEP_SECONDS", 1..Int.MAX_VALUE) ?: 3600),
                stt = FeatureSettings(flag("VORELIS_STT_ENABLED")),
                summary = FeatureSettings(flag("VORELIS_SUMMARY_ENABLED")),
                webhook = WebhookSettings(text("VORELIS_WEBHOOK_URL") != null),
                metrics = FeatureSettings(text("VORELIS_METRICS_TOKEN") != null),
                recording = RecordingSettings(
                    int("VORELIS_SEGMENT_SECONDS", 1..Int.MAX_VALUE),
                    int("VORELIS_RECONNECT_ATTEMPTS", 0..1000),
                    int("VORELIS_GAP_MIN_MILLIS", 0..3_600_000),
                ),
            )
        }

        fun currentVersion(): String =
            SettingsResponse::class.java.getResourceAsStream("/vorelis-version.txt")
                ?.use { it.readBytes().decodeToString().trim() }?.takeIf { it.isNotEmpty() && !it.startsWith("@") }
                ?: DEV_VERSION
    }
}
