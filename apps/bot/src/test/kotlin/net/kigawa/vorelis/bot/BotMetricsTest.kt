package net.kigawa.vorelis.bot

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

class BotMetricsTest {
    private val registry = SimpleMeterRegistry()
    private val metrics = BotMetrics(registry)

    private fun counter(name: String) = registry.get(name).counter().count()
    private fun gauge(name: String) = registry.get(name).gauge().value()

    @Test
    fun `all bot metrics are defined with no tags`() {
        val names = registry.meters.map { it.id.name }.toSet()
        assertEquals(
            setOf(
                "vorelis.active.sessions", "vorelis.voice.connections", "vorelis.audio.packets",
                "vorelis.audio.packets.dropped", "vorelis.audio.packet.loss", "vorelis.recording.buffer.usage.ratio",
                "vorelis.segments.skipped", "vorelis.lease.renew.failures", "vorelis.spool.bytes", "vorelis.voice.reconnects",
                "vorelis.voice.connect.failures",
            ),
            names,
        )
        assertTrue(registry.meters.all { it.id.tags.isEmpty() })
        assertEquals(0.0, counter("vorelis.voice.reconnects"))
    }

    @Test
    fun `receive handler counts packets, drops, sequence loss and buffer usage`() {
        val handler = RecordingReceiveHandler(metrics = metrics)
        // Sequence numbers 0, 1, then 5 (3 missing).
        assertTrue(handler.offer(packet(0)))
        assertTrue(handler.offer(packet(20)))
        assertTrue(handler.offer(packet(100)))
        assertEquals(3.0, counter("vorelis.audio.packets"))
        assertEquals(3.0, counter("vorelis.audio.packet.loss"))
        assertEquals(3.0 / RecordingReceiveHandler.QUEUE_CAPACITY, gauge("vorelis.recording.buffer.usage.ratio"))
        assertTrue(handler.packets.tryReceive().isSuccess)
        handler.packetConsumed()
        assertEquals(2.0 / RecordingReceiveHandler.QUEUE_CAPACITY, gauge("vorelis.recording.buffer.usage.ratio"))

        // Fill the buffer: the rest overflow and are dropped.
        var ms = 120L
        while (handler.droppedPackets == 0L) handler.offer(packet(ms.also { ms += 20 }))
        assertEquals(1.0, counter("vorelis.audio.packets.dropped"))
        assertEquals(1.0, gauge("vorelis.recording.buffer.usage.ratio"))

        handler.close()
        val before = counter("vorelis.audio.packets")
        handler.offer(packet(ms))
        assertEquals(before, counter("vorelis.audio.packets"))
    }

    @Test
    fun `spooling accumulates written bytes`(@TempDir dir: Path) {
        val spool = LocalSpool(dir)
        repeat(2) { n ->
            val segment = RecordedSegment(
                ObjectKey(1u, 2u, UUID.randomUUID(), 3u, 1 + n), 1u, 0, 20, 1, ByteArray(100 * (n + 1)),
            )
            spoolAndEnqueue(segment, spool, UUID.randomUUID(), metrics) { _, _ -> }
        }
        assertEquals(300.0, gauge("vorelis.spool.bytes"))
    }

    @Test
    fun `session and voice gauges rise during a run and return to zero`() = runBlocking {
        val sessionId = UUID.randomUUID()
        val connected = CompletableDeferred<Unit>()
        val stop = CompletableDeferred<Unit>()
        val seen = mutableListOf<Pair<Double, Double>>()
        val recording = RecordingRun(sessionId, SegmentRecorder(1u, 2u, sessionId, 60_000) { }, metrics) { _, _ -> true }
        recording.run(
            stop, connected, CompletableDeferred(),
            connect = { connected.complete(Unit) },
            setReceiver = { handler ->
                if (handler != null) {
                    seen += gauge("vorelis.active.sessions") to gauge("vorelis.voice.connections")
                    stop.complete(Unit)
                }
            },
        )
        assertEquals(listOf(1.0 to 1.0), seen)
        assertEquals(0.0, gauge("vorelis.active.sessions"))
        assertEquals(0.0, gauge("vorelis.voice.connections"))
    }

    @Test
    fun `failed join releases the session gauge`() {
        val sessionId = UUID.randomUUID()
        val disconnected = CompletableDeferred<Unit>()
        val recording = RecordingRun(sessionId, SegmentRecorder(1u, 2u, sessionId, 60_000) { }, metrics) { _, next ->
            next != RecordingStatus.IDLE
        }
        runCatching {
            runBlocking {
                recording.run(
                    CompletableDeferred(), CompletableDeferred(), disconnected,
                    connect = { disconnected.complete(Unit) }, setReceiver = { },
                )
            }
        }
        assertEquals(0.0, gauge("vorelis.active.sessions"))
        assertEquals(0.0, gauge("vorelis.voice.connections"))
        assertEquals(1.0, counter("vorelis.voice.connect.failures"))
    }

    @Test
    fun `failed lease renewals are counted for triage`() {
        assertEquals(0.0, counter("vorelis.lease.renew.failures"))
        metrics.leaseRenewFailed()
        assertEquals(1.0, counter("vorelis.lease.renew.failures"))
    }

    @Test
    fun `skipped segments are counted for triage`() {
        assertEquals(0.0, counter("vorelis.segments.skipped"))
        metrics.segmentSkipped()
        metrics.segmentSkipped()
        assertEquals(2.0, counter("vorelis.segments.skipped"))
    }
}
