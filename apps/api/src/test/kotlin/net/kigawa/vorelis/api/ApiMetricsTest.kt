package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.metrics.newPrometheusRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class ApiMetricsTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val session = tokens.issue("42", setOf(reads.guildA.id.toString()))

    private fun withApi(metrics: ApiMetrics, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, DiscordAuthorization(testSecret(), "client", testWeb.callbackUri), tokens, FakeDiscordOAuth(),
                reads, metrics,
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    @Test
    fun `metrics endpoint is disabled without a token`() = withApi(ApiMetrics(newPrometheusRegistry())) {
        assertEquals(HttpStatusCode.NotFound, client.get("/metrics").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/metrics") { bearerAuth("anything") }.status)
    }

    @Test
    fun `metrics endpoint rejects missing and wrong tokens`() = withApi(ApiMetrics(newPrometheusRegistry(), "scrape-secret")) {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/metrics").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/metrics") { bearerAuth("wrong") }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/metrics") { header("X-Metrics-Token", "wrong") }.status)
        // A user session is not a metrics credential.
        assertEquals(HttpStatusCode.Unauthorized, client.get("/metrics") { bearerAuth(session) }.status)
    }

    @Test
    fun `metrics endpoint serves prometheus text with a valid token`() {
        val metrics = ApiMetrics(newPrometheusRegistry(), "scrape-secret")
        metrics.registerPendingJobs(Duration.ofSeconds(10)) { 7 }
        withApi(metrics) {
            for (credentials in listOf<io.ktor.client.request.HttpRequestBuilder.() -> Unit>(
                { bearerAuth("scrape-secret") }, { header("X-Metrics-Token", "scrape-secret") },
            )) {
                val response = client.get("/metrics", credentials)
                assertEquals(HttpStatusCode.OK, response.status)
                assertTrue(response.headers[HttpHeaders.ContentType]!!.startsWith("text/plain"))
                val body = response.bodyAsText()
                assertTrue("# TYPE vorelis_jobs_pending gauge" in body, body)
                assertTrue("vorelis_jobs_pending 7.0" in body, body)
                assertTrue("jvm_memory_used_bytes" in body)
            }
        }
    }

    @Test
    fun `http metrics use route templates and never raw ids`() {
        val registry = SimpleMeterRegistry()
        withApi(ApiMetrics(registry)) {
            val id = UUID.randomUUID()
            client.get("/api/v1/recordings/$id") { bearerAuth(session) }
            client.get("/api/v1/recordings/${UUID.randomUUID()}") { bearerAuth(session) }
            client.get("/api/v1/recordings/$id/transcript") { bearerAuth(session) }
            client.get("/healthz")
            client.get("/no/such/$id")
            client.get("/healthz") { header(HttpHeaders.Host, "attacker-$id.example.test") }

            val timers = registry.meters.filter { it.id.name == "ktor.http.server.requests" }
            assertTrue(timers.isNotEmpty())
            val routes = timers.mapNotNull { it.id.getTag("route") }.toSet()
            assertTrue("/api/v1/recordings/{id}" in routes, routes.toString())
            assertTrue("/api/v1/recordings/{id}/transcript" in routes, routes.toString())
            assertTrue("/healthz" in routes, routes.toString())
            assertFalse(timers.flatMap { it.id.tags }.any { id.toString() in it.value }, "raw id leaked into a tag")
            // Request count and latency are recorded by the same timer.
            val detail = timers.first { it.id.getTag("route") == "/api/v1/recordings/{id}" } as io.micrometer.core.instrument.Timer
            assertEquals(2L, timers.filter { it.id.getTag("route") == "/api/v1/recordings/{id}" }.sumOf { (it as io.micrometer.core.instrument.Timer).count() })
            assertTrue(detail.id.tags.map { it.key }.toSet().all { it in setOf("method", "route", "status", "throwable") })
        }
    }
}
