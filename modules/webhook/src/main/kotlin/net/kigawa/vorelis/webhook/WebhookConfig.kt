package net.kigawa.vorelis.webhook

import java.net.URI
import java.time.Duration

class WebhookConfig(
    val url: String,
    val secret: String,
    val timeout: Duration = Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS),
) {
    init {
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid VORELIS_WEBHOOK_URL")
        }
        val host = uri.host
        require(host != null && uri.userInfo == null && uri.fragment == null) { "Invalid VORELIS_WEBHOOK_URL" }
        require(uri.scheme == "https" || (uri.scheme == "http" && host in LOOPBACK_HOSTS)) {
            "VORELIS_WEBHOOK_URL must use https (http is allowed only for localhost)"
        }
        require(secret.encodeToByteArray().size >= MIN_SECRET_BYTES) {
            "VORELIS_WEBHOOK_SECRET must be at least $MIN_SECRET_BYTES bytes"
        }
        require(timeout.toMillis() in 1_000..MAX_TIMEOUT_SECONDS * 1_000) { "Invalid VORELIS_WEBHOOK_TIMEOUT_SECONDS" }
    }

    // The secret must never reach logs or exception messages.
    override fun toString(): String = "WebhookConfig(url=${redactUrl(url)}, secret=<redacted>)"

    companion object {
        const val MIN_SECRET_BYTES = 32
        const val DEFAULT_TIMEOUT_SECONDS = 10L
        const val MAX_TIMEOUT_SECONDS = 120L
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

        /** Returns null when VORELIS_WEBHOOK_URL is unset (webhooks disabled). */
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): WebhookConfig? {
            val url = environment["VORELIS_WEBHOOK_URL"]?.takeIf(String::isNotBlank) ?: return null
            val secret = requireNotNull(environment["VORELIS_WEBHOOK_SECRET"]?.takeIf(String::isNotBlank)) {
                "VORELIS_WEBHOOK_SECRET is required when VORELIS_WEBHOOK_URL is set"
            }
            val seconds = environment["VORELIS_WEBHOOK_TIMEOUT_SECONDS"]
                ?.let { requireNotNull(it.toLongOrNull()) { "Invalid VORELIS_WEBHOOK_TIMEOUT_SECONDS" } }
                ?: DEFAULT_TIMEOUT_SECONDS
            return WebhookConfig(url, secret, Duration.ofSeconds(seconds))
        }
    }
}

/** scheme://host[:port]/path only: user info, query and fragment may carry credentials. */
internal fun redactUrl(url: String): String = try {
    val uri = URI(url)
    buildString {
        append(uri.scheme).append("://").append(uri.host)
        if (uri.port != -1) append(':').append(uri.port)
        append(uri.rawPath.orEmpty())
    }
} catch (_: Exception) {
    "<invalid url>"
}
