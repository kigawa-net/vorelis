package net.kigawa.vorelis.summarization

import java.net.URI
import java.time.Duration

class LlmConfig(
    val baseUrl: String,
    internal val apiKey: String? = null,
    val model: String,
    val timeout: Duration = Duration.ofSeconds(120),
    val maxInputChars: Int = SummaryGenerator.DEFAULT_MAX_INPUT_CHARS,
) {
    init {
        val url = runCatching { URI(baseUrl) }.getOrNull()
        require(url != null && url.scheme in setOf("http", "https") && url.host != null &&
            (url.port == -1 || url.port in 1..65535) &&
            url.userInfo == null && url.rawQuery == null && url.rawFragment == null) {
            "Invalid VORELIS_LLM_BASE_URL (expected an HTTP(S) URL without credentials, query, or fragment)"
        }
        require(model.isNotBlank()) { "VORELIS_LLM_MODEL must be set" }
        require(timeout >= Duration.ofMillis(1) && timeout <= Duration.ofMillis(Long.MAX_VALUE)) {
            "Invalid VORELIS_LLM_TIMEOUT_SECONDS"
        }
        require(maxInputChars >= 2) { "Invalid VORELIS_LLM_MAX_INPUT_CHARS (minimum 2)" }
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): LlmConfig {
            val timeoutSeconds = environment["VORELIS_LLM_TIMEOUT_SECONDS"]?.let {
                requireNotNull(it.toLongOrNull()) { "Invalid VORELIS_LLM_TIMEOUT_SECONDS" }
            } ?: 120L
            val maxInputChars = environment["VORELIS_LLM_MAX_INPUT_CHARS"]?.let {
                requireNotNull(it.toIntOrNull()) { "Invalid VORELIS_LLM_MAX_INPUT_CHARS" }
            } ?: SummaryGenerator.DEFAULT_MAX_INPUT_CHARS
            return LlmConfig(
                baseUrl = requireNotNull(environment["VORELIS_LLM_BASE_URL"]) { "VORELIS_LLM_BASE_URL must be set" },
                apiKey = environment["VORELIS_LLM_API_KEY"]?.takeIf(String::isNotBlank),
                model = environment["VORELIS_LLM_MODEL"].orEmpty(),
                timeout = Duration.ofSeconds(timeoutSeconds),
                maxInputChars = maxInputChars,
            )
        }
    }
}
