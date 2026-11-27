package net.kigawa.vorelis.webhook

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class WebhookSender internal constructor(
    private val config: WebhookConfig,
    engine: HttpClientEngineFactory<*>,
    private val clock: Clock = Clock.systemUTC(),
) : AutoCloseable {
    constructor(config: WebhookConfig) : this(config, CIO)

    private val client = HttpClient(engine) {
        followRedirects = false // A redirect could point at an internal address (SSRF).
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = config.timeout.toMillis()
            connectTimeoutMillis = config.timeout.toMillis()
            socketTimeoutMillis = config.timeout.toMillis()
        }
    }

    /** Sends one signed POST. Throws [WebhookException] unless the receiver answers 2xx. */
    suspend fun send(event: String, deliveryId: UUID, body: String) {
        val timestamp = clock.instant().epochSecond.toString()
        val signature = sign(config.secret, timestamp, body)
        var status: Int? = null
        try {
            val response = client.post(config.url) {
                contentType(ContentType.Application.Json)
                header(EVENT_HEADER, event)
                header(DELIVERY_HEADER, deliveryId.toString())
                header(TIMESTAMP_HEADER, timestamp)
                header(SIGNATURE_HEADER, "sha256=$signature")
                setBody(body)
            }
            status = response.status.value
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Exception messages can echo the request; keep only the fact that it failed.
            throw WebhookException(redactUrl(config.url), null)
        }
        if (status !in 200..299) throw WebhookException(redactUrl(config.url), status)
    }

    override fun close() = client.close()

    companion object {
        const val EVENT_HEADER = "X-Vorelis-Event"
        const val DELIVERY_HEADER = "X-Vorelis-Delivery"
        const val TIMESTAMP_HEADER = "X-Vorelis-Timestamp"
        const val SIGNATURE_HEADER = "X-Vorelis-Signature"

        /** Lower-case hex HMAC-SHA256 over "<timestamp>.<raw body>". */
        fun sign(secret: String, timestamp: String, body: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA256"))
            return mac.doFinal("$timestamp.$body".encodeToByteArray()).joinToString("") { "%02x".format(it) }
        }
    }
}

/** [status] is null when no HTTP response was received (I/O error, timeout). */
class WebhookException(val url: String, val status: Int?) :
    Exception("Webhook delivery failed (url=$url, HTTP status ${status ?: "unavailable"})") {
    val isRetryable: Boolean get() = status == null || status == 429 || status in 500..599

    /** Other 4xx and unexpected 3xx (redirects are never followed) will not succeed on retry. */
    val isConfigurationError: Boolean get() = !isRetryable
}
