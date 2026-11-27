package net.kigawa.vorelis.webhook

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class WebhookSenderTest {
    private val secret = "abcdefghijklmnopqrstuvwxyz012345"
    private val url = "https://hooks.example.test/vorelis"
    private val clock = Clock.fixed(Instant.ofEpochSecond(1_700_000_000), ZoneOffset.UTC)

    @Test
    fun `signature matches a known HMAC-SHA256 vector over timestamp dot body`() {
        // printf '1700000000.{"a":1}' | openssl dgst -sha256 -hmac <secret>
        assertEquals(
            EXPECTED_SIGNATURE,
            WebhookSender.sign(secret, "1700000000", """{"a":1}"""),
        )
    }

    @Test
    fun `posts JSON with event delivery timestamp and signature headers`() = runBlocking {
        val delivery = UUID.randomUUID()
        val body = """{"a":1}"""
        sender { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals(url, request.url.toString())
            assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
            assertEquals(body, request.body.toByteArray().decodeToString())
            assertEquals("recording.completed", request.headers["X-Vorelis-Event"])
            assertEquals(delivery.toString(), request.headers["X-Vorelis-Delivery"])
            assertEquals("1700000000", request.headers["X-Vorelis-Timestamp"])
            assertEquals("sha256=$EXPECTED_SIGNATURE", request.headers["X-Vorelis-Signature"])
            respond("", HttpStatusCode.NoContent)
        }.use { it.send("recording.completed", delivery, body) }
    }

    @Test
    fun `does not follow redirects and treats them as permanent`() = runBlocking {
        var requests = 0
        val failure = sender { request ->
            requests++
            assertEquals(url, request.url.toString())
            respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "http://169.254.169.254/"))
        }.use { assertThrows<WebhookException> { runBlocking { it.send("e", UUID.randomUUID(), "{}") } } }
        assertEquals(1, requests)
        assertEquals(302, failure.status)
        assertTrue(failure.isConfigurationError)
    }

    @Test
    fun `classifies statuses and I O errors`() = runBlocking {
        fun outcome(handler: MockRequestHandler) = sender(handler).use {
            assertThrows<WebhookException> { runBlocking { it.send("e", UUID.randomUUID(), "{}") } }
        }
        for (status in listOf(429, 500, 502, 503)) {
            val failure = outcome { respondError(HttpStatusCode.fromValue(status)) }
            assertEquals(status, failure.status)
            assertTrue(failure.isRetryable, "$status")
            assertFalse(failure.isConfigurationError, "$status")
        }
        for (status in listOf(400, 401, 403, 404, 410)) {
            val failure = outcome { respondError(HttpStatusCode.fromValue(status)) }
            assertTrue(failure.isConfigurationError, "$status")
            assertFalse(failure.isRetryable, "$status")
        }
        val io = outcome { throw IOException("connection reset $secret") }
        assertNull(io.status)
        assertTrue(io.isRetryable)
        for (status in listOf(200, 201, 204)) {
            sender { respond("", HttpStatusCode.fromValue(status)) }.use { it.send("e", UUID.randomUUID(), "{}") }
        }
    }

    @Test
    fun `exceptions carry the redacted URL and status but never the secret or body`() = runBlocking {
        val urlWithCredentials = "https://user:pw@hooks.example.test:8443/vorelis?token=querysecret"
        val body = """{"private":"payload-body-marker"}"""
        val config = WebhookConfig("https://hooks.example.test/vorelis", secret)
        val http = sender(config) { respondError(HttpStatusCode.BadRequest, body) }
        val statusFailure = http.use { assertThrows<WebhookException> { runBlocking { it.send("e", UUID.randomUUID(), body) } } }
        val ioFailure = sender(config) { throw IOException("boom $secret $body") }
            .use { assertThrows<WebhookException> { runBlocking { it.send("e", UUID.randomUUID(), body) } } }
        for (failure in listOf(statusFailure, ioFailure)) {
            val text = failure.toString() + failure.cause
            assertTrue(text.contains("https://hooks.example.test/vorelis"))
            assertFalse(text.contains(secret))
            assertFalse(text.contains("payload-body-marker"))
        }
        assertTrue(statusFailure.message!!.contains("400"))
        assertEquals("https://hooks.example.test:8443/vorelis", redactUrl(urlWithCredentials))
        assertFalse(WebhookConfig(url, secret).toString().contains(secret))
    }

    private fun sender(handler: MockRequestHandler) = sender(WebhookConfig(url, secret), handler)

    private fun sender(config: WebhookConfig, handler: MockRequestHandler) =
        WebhookSender(config, object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit) = MockEngine.create {
                block()
                addHandler(handler)
            }
        }, clock)



    private companion object {
        const val EXPECTED_SIGNATURE = "3b107c0e118efa53c6e74344c8793156b3d63724d281e3b5ee325a75ca4991b0"
    }
}
