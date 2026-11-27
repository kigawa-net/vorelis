package net.kigawa.vorelis.metrics

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class MetricsServerTest {
    private val registry = newPrometheusRegistry()

    private fun get(port: Int, path: String = "/metrics", vararg headers: String): HttpResponse<String> =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).apply { if (headers.isNotEmpty()) headers(*headers) }.build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    @Test
    fun `serves prometheus text only with the token`() {
        Counter.builder(MetricNames.UPLOAD_FAILURES).register(registry).increment()
        MetricsServer(registry, "secret", 0).use { server ->
            assertEquals(401, get(server.port).statusCode())
            assertEquals(401, get(server.port, "/metrics", "Authorization", "Bearer wrong").statusCode())
            assertEquals(404, get(server.port, "/other", "Authorization", "Bearer secret").statusCode())
            for (headers in listOf(arrayOf("Authorization", "Bearer secret"), arrayOf("X-Metrics-Token", "secret"))) {
                val response = get(server.port, "/metrics", *headers)
                assertEquals(200, response.statusCode())
                assertTrue(response.headers().firstValue("Content-Type").get().startsWith("text/plain"))
                assertTrue("vorelis_upload_failures_total 1.0" in response.body())
                assertTrue("jvm_memory_used_bytes" in response.body())
            }
        }
    }

    @Test
    fun `config is disabled without a token and defaults to port 9101`() {
        assertNull(MetricsServerConfig.fromEnvironment(emptyMap()))
        assertNull(MetricsServerConfig.fromEnvironment(mapOf("VORELIS_METRICS_TOKEN" to " ")))
        assertEquals(9101, MetricsServerConfig.fromEnvironment(mapOf("VORELIS_METRICS_TOKEN" to "t"))!!.port)
        assertEquals(
            9200,
            MetricsServerConfig.fromEnvironment(mapOf("VORELIS_METRICS_TOKEN" to "t", "VORELIS_METRICS_PORT" to "9200"))!!.port,
        )
    }

    @Test
    fun `cached gauge reloads only after the ttl and keeps the last value on failure`() {
        var now = 0L
        var calls = 0
        var fail = false
        val cache = TtlCachedValue(Duration.ofSeconds(10), { now }) {
            calls++
            if (fail) error("db down")
            calls * 10L
        }
        assertEquals(10.0, cache.get())
        assertEquals(10.0, cache.get())
        assertEquals(1, calls)
        now += Duration.ofSeconds(11).toNanos()
        fail = true
        assertEquals(10.0, cache.get())
        assertEquals(2, calls)
        assertTrue(SimpleMeterRegistry().cachedGauge("x.y", "d", Duration.ofSeconds(1)) { 3 }.get() == 3.0)
    }
}
