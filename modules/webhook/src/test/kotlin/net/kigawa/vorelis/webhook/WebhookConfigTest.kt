package net.kigawa.vorelis.webhook

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration

class WebhookConfigTest {
    private val secret = "abcdefghijklmnopqrstuvwxyz012345"

    @Test
    fun `unset URL disables webhooks`() {
        assertNull(WebhookConfig.fromEnvironment(emptyMap()))
        assertNull(WebhookConfig.fromEnvironment(mapOf("VORELIS_WEBHOOK_URL" to " ")))
    }

    @Test
    fun `reads URL secret and timeout from the environment`() {
        val config = WebhookConfig.fromEnvironment(mapOf(
            "VORELIS_WEBHOOK_URL" to "https://example.test/hook",
            "VORELIS_WEBHOOK_SECRET" to secret,
            "VORELIS_WEBHOOK_TIMEOUT_SECONDS" to "5",
        ))!!
        assertEquals(Duration.ofSeconds(5), config.timeout)
        assertEquals(Duration.ofSeconds(10), WebhookConfig("https://example.test", secret).timeout)
    }

    @Test
    fun `requires a secret when the URL is set`() {
        assertThrows<IllegalArgumentException> {
            WebhookConfig.fromEnvironment(mapOf("VORELIS_WEBHOOK_URL" to "https://example.test/hook"))
        }
    }

    @Test
    fun `rejects short secrets`() {
        assertThrows<IllegalArgumentException> { WebhookConfig("https://example.test", "x".repeat(31)) }
        WebhookConfig("https://example.test", "x".repeat(32))
    }

    @Test
    fun `allows https and loopback http only, without user info`() {
        for (ok in listOf("https://example.test/a", "http://localhost:8080/a", "http://127.0.0.1/a", "http://[::1]:9/a")) {
            WebhookConfig(ok, secret)
        }
        for (bad in listOf(
            "http://example.test/a", "ftp://example.test", "https://user:pw@example.test", "not a url",
            "http://localhost.example.test/", "https:///path", "https://example.test/#frag",
        )) {
            assertThrows<IllegalArgumentException>(bad) { WebhookConfig(bad, secret) }
        }
    }

    @Test
    fun `rejects invalid timeouts`() {
        for (value in listOf("0", "121", "abc")) {
            assertThrows<IllegalArgumentException>(value) {
                WebhookConfig.fromEnvironment(mapOf(
                    "VORELIS_WEBHOOK_URL" to "https://example.test",
                    "VORELIS_WEBHOOK_SECRET" to secret,
                    "VORELIS_WEBHOOK_TIMEOUT_SECONDS" to value,
                ))
            }
        }
    }
}
