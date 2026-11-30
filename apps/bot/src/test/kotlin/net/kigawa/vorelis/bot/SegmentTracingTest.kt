package net.kigawa.vorelis.bot

import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import net.kigawa.vorelis.observability.Tracing
import net.kigawa.vorelis.storage.api.ObjectKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class SegmentTracingTest {
    private val segment = RecordedSegment(ObjectKey(1u, 2u, UUID.randomUUID(), 3u, 1), 9u, 0, 20, 7, ByteArray(123))

    @Test
    fun `segment write span carries size attributes only`() {
        val exporter = InMemorySpanExporter.create()
        val tracing = Tracing.forExporter(exporter, "vorelis-bot")
        tracing.tracer.traceSegmentWrite(segment) { }
        val span = exporter.finishedSpanItems.single()
        assertEquals("segment.write", span.name)
        assertEquals(123L, span.attributes.get(AttributeKey.longKey("bytes")))
        assertEquals(7L, span.attributes.get(AttributeKey.longKey("packets")))
        assertEquals(2, span.attributes.size())
        tracing.close()
    }

    @Test
    fun `failed write marks the span as an error and rethrows`() {
        val exporter = InMemorySpanExporter.create()
        val tracing = Tracing.forExporter(exporter, "vorelis-bot")
        assertThrows(IllegalStateException::class.java) { tracing.tracer.traceSegmentWrite(segment) { error("x") } }
        assertEquals(StatusCode.ERROR, exporter.finishedSpanItems.single().status.statusCode)
        tracing.close()
    }
}
