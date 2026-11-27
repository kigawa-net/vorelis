package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class RateLimitTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val session = tokens.issue("42", setOf(reads.guildA.id.toString()))
    private val otherSession = tokens.issue("43", setOf(reads.guildA.id.toString()))
    private var now = 1_000_000_000_000L
    private val seconds = 1_000_000_000L

    private fun limiter(perMinute: Int = 3, anon: Int = 2, hops: Int = 0) =
        RateLimiter(RateLimitConfig(perMinute, anon, hops), { now })

    private fun withApi(limiter: RateLimiter, hops: Int = 0, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, FakeDiscordOAuth(), reads, ApiMetrics(), AuditSink.None, limiter, hops,
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    @Test
    fun `authenticated requests pass up to the limit then get 429 with Retry-After and recover over time`() =
        withApi(limiter(perMinute = 3)) {
            repeat(3) { assertEquals(HttpStatusCode.OK, client.get("/api/v1/me") { bearerAuth(session) }.status) }
            val limited = client.get("/api/v1/me") { bearerAuth(session) }
            assertError(limited, HttpStatusCode.TooManyRequests, "rate_limited")
            // 3 per minute = one token per 20 s
            assertEquals("20", limited.headers[HttpHeaders.RetryAfter])
            now += 10 * seconds
            assertEquals("10", client.get("/api/v1/me") { bearerAuth(session) }.headers[HttpHeaders.RetryAfter])
            now += 10 * seconds
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/me") { bearerAuth(session) }.status)
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/me") { bearerAuth(session) }.status)
            now += 120 * seconds
            repeat(3) { assertEquals(HttpStatusCode.OK, client.get("/api/v1/me") { bearerAuth(session) }.status) }
        }

    @Test
    fun `users and anonymous clients have separate buckets and invalid tokens count as anonymous`() =
        withApi(limiter(perMinute = 2, anon = 2)) {
            repeat(2) { client.get("/api/v1/me") { bearerAuth(session) } }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/me") { bearerAuth(session) }.status)
            assertEquals(HttpStatusCode.OK, client.get("/api/v1/me") { bearerAuth(otherSession) }.status)
            // anonymous bucket is untouched by the exhausted user
            assertError(client.get("/api/v1/me"), HttpStatusCode.Unauthorized, "unauthorized")
            assertError(client.get("/api/v1/me") { bearerAuth("forged") }, HttpStatusCode.Unauthorized, "unauthorized")
            assertError(client.get("/api/v1/me") { bearerAuth("forged2") }, HttpStatusCode.TooManyRequests, "rate_limited")
        }

    @Test
    fun `healthz and metrics are never limited`() = withApi(limiter(perMinute = 1, anon = 1)) {
        repeat(10) {
            assertEquals(HttpStatusCode.OK, client.get("/healthz").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/metrics").status)
        }
        // the anonymous bucket was not consumed by those
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/me").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/me").status)
    }

    @Test
    fun `X-Forwarded-For is ignored unless proxy hops are configured`() {
        withApi(limiter(anon = 1)) {
            for (ip in listOf("1.1.1.1", "2.2.2.2")) {
                client.get("/api/v1/me") { header("X-Forwarded-For", ip) }
            }
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/me") { header("X-Forwarded-For", "3.3.3.3") }.status)
        }
        withApi(limiter(anon = 1), hops = 1) {
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/me") { header("X-Forwarded-For", "9.9.9.9, 1.1.1.1") }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/me") { header("X-Forwarded-For", "9.9.9.9, 2.2.2.2") }.status)
            // spoofed leftmost entry does not buy a new bucket
            assertEquals(HttpStatusCode.TooManyRequests, client.get("/api/v1/me") { header("X-Forwarded-For", "8.8.8.8, 2.2.2.2") }.status)
        }
    }

    @Test
    fun `clientIp trusts only the hop-th entry from the right and falls back safely`() {
        assertEquals("peer", clientIp("peer", listOf("1.1.1.1"), 0))
        assertEquals("1.1.1.1", clientIp("peer", listOf("6.6.6.6, 1.1.1.1"), 1))
        assertEquals("6.6.6.6", clientIp("peer", listOf("6.6.6.6", "1.1.1.1, 2.2.2.2"), 3))
        assertEquals("peer", clientIp("peer", emptyList(), 1))
        assertEquals("peer", clientIp("peer", listOf("1.1.1.1"), 2))
        assertEquals("peer", clientIp("peer", listOf("not an ip"), 1))
        assertEquals("2001:db8::1", clientIp("peer", listOf("2001:db8::1"), 1))
    }

    @Test
    fun `idle buckets are swept and the bucket count stays bounded`() {
        val limiter = RateLimiter(RateLimitConfig(5, 5), { now }, idleNanos = 300 * seconds, sweepIntervalNanos = 60 * seconds, maxBuckets = 50)
        repeat(40) { limiter.checkAnonymous("10.0.0.$it") }
        assertEquals(40, limiter.size)
        now += 301 * seconds
        limiter.checkAnonymous("10.9.9.9")
        assertEquals(1, limiter.size)
        // more distinct keys than the cap share an overflow bucket instead of growing the map
        repeat(500) { limiter.checkAnonymous("10.1.${it / 200}.${it % 200}") }
        assertTrue(limiter.size <= 51, "size=${limiter.size}")
    }

    @Test
    fun `config validation and environment parsing`() {
        val config = RateLimitConfig.fromEnvironment(
            mapOf("VORELIS_RATE_LIMIT_PER_MINUTE" to "10", "VORELIS_RATE_LIMIT_ANON_PER_MINUTE" to "20", "VORELIS_TRUSTED_PROXY_HOPS" to "2"),
        )
        assertEquals(Triple(10, 20, 2), Triple(config.perMinute, config.anonPerMinute, config.trustedProxyHops))
        assertEquals(Triple(60, 120, 0), RateLimitConfig.fromEnvironment(emptyMap()).let { Triple(it.perMinute, it.anonPerMinute, it.trustedProxyHops) })
        for (bad in listOf("VORELIS_RATE_LIMIT_PER_MINUTE" to "0", "VORELIS_RATE_LIMIT_ANON_PER_MINUTE" to "x", "VORELIS_TRUSTED_PROXY_HOPS" to "-1")) {
            org.junit.jupiter.api.assertThrows<IllegalArgumentException> { RateLimitConfig.fromEnvironment(mapOf(bad)) }
        }
    }
}
