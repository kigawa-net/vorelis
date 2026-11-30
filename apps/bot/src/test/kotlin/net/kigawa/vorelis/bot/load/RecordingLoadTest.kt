package net.kigawa.vorelis.bot.load

import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.audio.RecordedPacket
import net.kigawa.vorelis.bot.AsyncSegmentSink
import net.kigawa.vorelis.bot.RecordedSegment
import net.kigawa.vorelis.bot.RecordingReceiveHandler
import net.kigawa.vorelis.bot.PacketGapSink
import net.kigawa.vorelis.bot.SegmentRecorder
import net.kigawa.vorelis.bot.SegmentSink
import net.kigawa.vorelis.bot.spoolAndEnqueue
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Load test for the recording path: producer (stands in for the JDA receive thread) ->
 * [RecordingReceiveHandler] (bounded channel, drop on full) -> consumer thread -> [SegmentRecorder] ->
 * real spool file I/O. Job enqueue and gap storage are in-memory fakes.
 *
 * Run with `./gradlew :apps:bot:loadTest -Pspeakers=20 -Pminutes=10`; see ADR 0024.
 */
@Tag("load")
class RecordingLoadTest {
    private val speakers = Integer.getInteger("load.speakers", 20)
    private val minutes = Integer.getInteger("load.minutes", 10)
    private val speedup = System.getProperty("load.speedup", "20").toDouble()
    private val payloadBytes = Integer.getInteger("load.payloadBytes", 120)
    private val queueCapacity = Integer.getInteger("load.queue", AsyncSegmentSink.DEFAULT_CAPACITY)
    /** `false` reproduces the pre-ADR-0031 synchronous publish for comparison. */
    private val async = System.getProperty("load.async", "true").toBoolean()
    private val segmentMillis = 60_000L

    @Test
    fun `20 speakers record without drops`(@TempDir root: Path) {
        val spool = LocalSpool(root)
        val handler = RecordingReceiveHandler(System.nanoTime())
        val sessionId = UUID.randomUUID()
        val trackId = UUID.randomUUID()
        val enqueued = AtomicLong()
        val segments = AtomicLong()
        val segmentBytes = AtomicLong()
        val gaps = AtomicLong()
        val perUserSegments = java.util.concurrent.ConcurrentHashMap<ULong, Int>()
        val gapSink = object : PacketGapSink {
            override fun trackFor(userId: ULong, ssrc: UInt) = trackId
            override fun record(trackId: UUID, startMillis: Long, endMillis: Long) {
                gaps.incrementAndGet()
            }
        }
        val store = { segment: RecordedSegment ->
            spoolAndEnqueue(segment, spool, trackId) { _, _ -> enqueued.incrementAndGet() }
            segments.incrementAndGet()
            segmentBytes.addAndGet(segment.bytes.size.toLong())
            perUserSegments.merge(segment.key.userId, 1, Int::plus)
            Unit
        }
        val sink = if (async) AsyncSegmentSink(store, queueCapacity) else SegmentSink { store(it) }
        val recorder = SegmentRecorder(1u, 2u, sessionId, segmentMillis, gaps = gapSink, sink = sink)

        val ticks = minutes * 60_000L / 20
        val total = ticks * speakers
        val payload = ByteArray(payloadBytes) { (it * 31).toByte() }

        var peakHeap = 0L
        val sampling = AtomicBoolean(true)
        val sampler = thread(isDaemon = true, name = "heap-sampler") {
            val rt = Runtime.getRuntime()
            while (sampling.get()) {
                peakHeap = maxOf(peakHeap, rt.totalMemory() - rt.freeMemory())
                Thread.sleep(50)
            }
        }
        val consumed = AtomicLong()
        var maxAppendNanos = 0L
        val consumer = thread(name = "load-consumer") {
            runBlocking {
                for (packet in handler.packets) {
                    handler.packetConsumed()
                    val t0 = System.nanoTime()
                    recorder.append(packet)
                    maxAppendNanos = maxOf(maxAppendNanos, System.nanoTime() - t0)
                    consumed.incrementAndGet()
                }
            }
            recorder.flush()
            recorder.close()
        }

        val start = System.nanoTime()
        val perTickNanos = if (speedup > 0) (20_000_000L / speedup).toLong() else 0L
        for (tick in 0 until ticks) {
            if (perTickNanos > 0) {
                val due = start + tick * perTickNanos
                while (System.nanoTime() < due) Thread.onSpinWait()
            }
            val millis = tick * 20
            for (s in 0 until speakers) {
                handler.offer(
                    RecordedPacket(
                        1000L + s, 5000 + s, (tick and 0xFFFF).toInt(), (tick * 960).toInt(),
                        millis, System.nanoTime(), payload,
                    ),
                )
            }
        }
        handler.close()
        consumer.join()
        val elapsedNanos = System.nanoTime() - start
        sampling.set(false)
        sampler.join()

        val rt = Runtime.getRuntime()
        val seconds = elapsedNanos / 1e9
        val expectedSegments = (minutes * 60_000L / segmentMillis).toInt()
        val expectedPerUser = if (minutes * 60_000L % segmentMillis == 0L) expectedSegments else expectedSegments + 1
        val result = """
            |speakers=$speakers minutes=$minutes speedup=${if (speedup > 0) speedup else "max"} payloadBytes=$payloadBytes async=$async queue=$queueCapacity
            |packets_total=$total packets_consumed=${consumed.get()}
            |elapsed_sec=${"%.2f".format(seconds)} throughput_pps=${"%.0f".format(total / seconds)}
            |dropped=${handler.droppedPackets}
            |max_append_ms=${"%.1f".format(maxAppendNanos / 1e6)} (consumer stall; buffer=${RecordingReceiveHandler.QUEUE_CAPACITY} packets = ${RecordingReceiveHandler.QUEUE_CAPACITY / speakers * 20} ms at real time)
            |segments=${segments.get()} expected_segments=${expectedPerUser * speakers} jobs_enqueued=${enqueued.get()}
            |segment_bytes=${segmentBytes.get()}
            |peak_heap_mb=${peakHeap shr 20} max_heap_mb=${rt.maxMemory() shr 20}
            |gaps=${gaps.get()}
        """.trimMargin()
        println("LOADTEST RESULT\n$result")
        System.getProperty("load.report")?.let { Files.writeString(Path.of(it), result + "\n") }

        // Acceptance criteria (ADR 0024).
        assertEquals(total, consumed.get() + handler.droppedPackets)
        if (speedup > 0) assertEquals(0L, handler.droppedPackets, "no drops when paced")
        if (handler.droppedPackets == 0L) {
            assertEquals(expectedPerUser * speakers, segments.get().toInt())
            assertTrue(perUserSegments.values.all { it == expectedPerUser })
            assertEquals(0L, gaps.get())
        }
        assertEquals(segments.get(), enqueued.get())
        assertTrue(peakHeap < rt.maxMemory() * 0.8, "peak heap ${peakHeap shr 20} MB exceeds 80% of -Xmx")
    }
}
