package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.observability.Tracing
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ApiTracingTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val session = tokens.issue("42", setOf(reads.guildA.id.toString()))

    private fun withTracing(block: suspend ApplicationTestBuilder.(InMemorySpanExporter) -> Unit) {
        val exporter = InMemorySpanExporter.create()
        val tracing = Tracing.forExporter(exporter, "vorelis-api")
        testApplication {
            application {
                apiModule(
                    testWeb, DiscordAuthorization(testSecret(), "client", testWeb.callbackUri), tokens, FakeDiscordOAuth(),
                    reads, ApiMetrics(), tracer = tracing.tracer,
                ) { _, _, _ -> "https://s3.example.test/signed" }
            }
            block(exporter)
        }
        tracing.close()
    }

    private fun SpanData.attr(name: String): String? = attributes.get(AttributeKey.stringKey(name))

    @Test
    fun `records route template and status without raw path or query`() = withTracing { exporter ->
        val id = reads.recordingA.id
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/recordings/$id?secret=1") { bearerAuth(session) }.status)
        val span = exporter.finishedSpanItems.single()
        assertEquals("HTTP GET /api/v1/recordings/{id}", span.name)
        assertEquals("GET", span.attr("http.method"))
        assertEquals("/api/v1/recordings/{id}", span.attr("http.route"))
        assertEquals(200L, span.attributes.get(AttributeKey.longKey("http.status_code")))
        for ((_, value) in span.attributes.asMap()) {
            assertFalse(value.toString().contains(id.toString()) || value.toString().contains("secret"))
        }
    }

    @Test
    fun `excludes healthz and metrics`() = withTracing { exporter ->
        client.get("/healthz")
        client.get("/metrics")
        assertTrue(exporter.finishedSpanItems.isEmpty())
    }

    @Test
    fun `records error statuses`() = withTracing { exporter ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/recordings/invalid").status)
        val span = exporter.finishedSpanItems.single()
        assertEquals(401L, span.attributes.get(AttributeKey.longKey("http.status_code")))
        assertNull(span.attr("http.url"))
    }
}
