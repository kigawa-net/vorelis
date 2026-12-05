package net.kigawa.vorelis.transcription

import java.net.URI
import java.time.Duration

class TranscriberConfig(
    val baseUrl: String,
    internal val apiKey: String? = null,
    val model: String,
    val language: String? = null,
    val timeout: Duration = Duration.ofSeconds(120),
    /** Silero VAD で無音を落としてから転写する（幻覚・無音区間の誤認識を減らす）。 */
    val vadFilter: Boolean = false,
) {
    init {
        val url = runCatching { URI(baseUrl) }.getOrNull()
        require(url != null && (url.scheme == "http" || url.scheme == "https") && url.host != null &&
            (url.port == -1 || url.port in 1..65535) &&
            url.userInfo == null && url.rawQuery == null && url.rawFragment == null) {
            "Invalid VORELIS_STT_BASE_URL (expected an HTTP(S) URL without credentials, query, or fragment)"
        }
        require(model.isNotBlank()) { "VORELIS_STT_MODEL must be set" }
        require(timeout >= Duration.ofMillis(1) && timeout <= Duration.ofMillis(Long.MAX_VALUE)) {
            "Invalid VORELIS_STT_TIMEOUT_SECONDS"
        }
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): TranscriberConfig {
            val seconds = environment["VORELIS_STT_TIMEOUT_SECONDS"]?.let {
                requireNotNull(it.toLongOrNull()) { "Invalid VORELIS_STT_TIMEOUT_SECONDS" }
            } ?: 120L
            val vadFilter = environment["VORELIS_STT_VAD_FILTER"]?.trim()?.lowercase()?.let {
                require(it == "true" || it == "false") { "VORELIS_STT_VAD_FILTER must be true or false" }
                it == "true"
            } ?: false
            return TranscriberConfig(
                baseUrl = requireNotNull(environment["VORELIS_STT_BASE_URL"]) { "VORELIS_STT_BASE_URL must be set" },
                apiKey = environment["VORELIS_STT_API_KEY"]?.takeIf(String::isNotBlank),
                model = environment["VORELIS_STT_MODEL"].orEmpty(),
                language = environment["VORELIS_STT_LANGUAGE"]?.takeIf(String::isNotBlank),
                timeout = Duration.ofSeconds(seconds),
                vadFilter = vadFilter,
            )
        }
    }
}
