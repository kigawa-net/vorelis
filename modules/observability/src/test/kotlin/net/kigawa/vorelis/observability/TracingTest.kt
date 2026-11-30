package net.kigawa.vorelis.observability

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TracingTest {
    @Test
    fun `is a no-op without an endpoint`() {
        Tracing.fromEnvironment("svc", "1", emptyMap()).use { tracing ->
            assertFalse(tracing.enabled)
            val span = tracing.tracer.spanBuilder("x").startSpan()
            assertFalse(span.spanContext.isValid)
            span.end()
        }
    }

    @Test
    fun `blank endpoint is a no-op`() {
        Tracing.fromEnvironment("svc", "1", mapOf("VORELIS_OTEL_ENDPOINT" to " ")).use { assertFalse(it.enabled) }
    }

    @Test
    fun `endpoint enables the sdk and closes cleanly`() {
        Tracing.fromEnvironment("svc", "1", mapOf("VORELIS_OTEL_ENDPOINT" to "http://127.0.0.1:1")).use {
            assertTrue(it.enabled)
        }
    }

    @Test
    fun `exports spans with resource attributes`() {
        val exporter = InMemorySpanExporter.create()
        val tracing = Tracing.forExporter(exporter, "api", "1.2.3", TracingConfig(null, 1.0, "prod"))
        tracing.tracer.spanBuilder("hello").startSpan().end()
        val span = exporter.finishedSpanItems.single()
        assertEquals("hello", span.name)
        val resource = span.resource.attributes
        assertEquals("api", resource.get(AttributeKey.stringKey("service.name")))
        assertEquals("1.2.3", resource.get(AttributeKey.stringKey("service.version")))
        assertEquals("prod", resource.get(AttributeKey.stringKey("deployment.environment")))
        tracing.close()
    }

    @Test
    fun `sample ratio 0 exports nothing`() {
        val exporter = InMemorySpanExporter.create()
        Tracing.forExporter(exporter, config = TracingConfig(null, 0.0, null)).use { tracing ->
            tracing.tracer.spanBuilder("hello").startSpan().end()
        }
        assertTrue(exporter.finishedSpanItems.isEmpty())
    }

    @Test
    fun `parses and validates the environment`() {
        val config = TracingConfig.fromEnvironment(mapOf("VORELIS_OTEL_SAMPLE_RATIO" to "0.25", "VORELIS_ENV" to "dev"))
        assertEquals(0.25, config.sampleRatio)
        assertEquals("dev", config.environment)
        assertEquals(1.0, TracingConfig.fromEnvironment(emptyMap()).sampleRatio)
        assertThrows(IllegalArgumentException::class.java) {
            TracingConfig.fromEnvironment(mapOf("VORELIS_OTEL_SAMPLE_RATIO" to "2"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TracingConfig.fromEnvironment(mapOf("VORELIS_OTEL_SAMPLE_RATIO" to "abc"))
        }
    }
}
