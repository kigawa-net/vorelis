package net.kigawa.vorelis.bot

import net.kigawa.vorelis.storage.api.ObjectKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.time.Duration

class AsyncSegmentSinkTest {
    private val session = UUID.randomUUID()

    private fun segment(n: Int) =
        RecordedSegment(ObjectKey(1u, 2u, session, 3u, n), 9u, 0, 1, 1, byteArrayOf(n.toByte()))

    @Test
    fun `segments are handled in submission order and flush waits for them`() {
        val handled = CopyOnWriteArrayList<Int>()
        val sink = AsyncSegmentSink({ Thread.sleep(2); handled.add(it.key.segment) }, capacity = 4)
        repeat(50) { sink.submit(segment(it + 1)) }
        sink.flush()
        assertEquals((1..50).toList(), handled)
        sink.close()
    }

    @Test
    fun `close flushes the remainder and rejects later submissions`() {
        val handled = CopyOnWriteArrayList<Int>()
        val sink = AsyncSegmentSink({ Thread.sleep(5); handled.add(it.key.segment) }, capacity = 8)
        repeat(8) { sink.submit(segment(it + 1)) }
        sink.close()
        assertEquals((1..8).toList(), handled)
        assertThrows<IllegalStateException> { sink.submit(segment(99)) }
    }

    @Test
    fun `a full queue blocks the submitter and nothing is lost`() {
        val gate = CountDownLatch(1)
        val handled = CopyOnWriteArrayList<Int>()
        val sink = AsyncSegmentSink({ gate.await(); handled.add(it.key.segment) }, capacity = 2)
        val submitted = CopyOnWriteArrayList<Int>()
        val producer = thread {
            repeat(10) { sink.submit(segment(it + 1)); submitted.add(it + 1) }
        }
        Thread.sleep(300)
        // 1 in the worker + 2 queued; the 4th submit is blocked.
        assertTrue(producer.isAlive, "producer should be blocked by back-pressure")
        assertTrue(submitted.size <= 3, "submitted ${submitted.size}")
        assertTrue(handled.isEmpty())
        gate.countDown()
        producer.join(5_000)
        assertFalse(producer.isAlive)
        sink.close()
        assertEquals((1..10).toList(), handled)
    }

    @Test
    fun `a failing segment is reported and does not stop the worker`() {
        val handled = CopyOnWriteArrayList<Int>()
        val failed = CopyOnWriteArrayList<Int>()
        val sink = AsyncSegmentSink(
            { if (it.key.segment == 2) error("boom") else handled.add(it.key.segment) },
            onFailure = { s, _ -> failed.add(s.key.segment) },
        )
        (1..4).forEach { sink.submit(segment(it)) }
        sink.close()
        assertEquals(listOf(1, 3, 4), handled)
        assertEquals(listOf(2), failed)
    }

    @Test
    fun `close returns promptly when the worker is already dead and the queue is full`() {
        val before = Thread.getAllStackTraces().keys.mapTo(mutableSetOf()) { it.id }
        val sink = AsyncSegmentSink({ }, capacity = 2)
        val worker = Thread.getAllStackTraces().keys
            .single { it.name == "segment-sink" && it.id !in before }
        worker.interrupt()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        // The dead worker never drains these; without the guard, close() would block on them forever.
        sink.submit(segment(1))
        sink.submit(segment(2))
        assertTimeoutPreemptively(Duration.ofSeconds(5)) { sink.close() }
    }

    @Test
    fun `recorder keeps recording when the async sink fails, and flush waits for the sink`() {
        val handled = CopyOnWriteArrayList<Int>()
        val done = AtomicBoolean()
        val sink = AsyncSegmentSink(
            {
                if (it.key.segment == 1) error("boom")
                Thread.sleep(100)
                handled.add(it.key.segment)
                done.set(true)
            },
            onFailure = { _, _ -> },
        )
        val recorder = SegmentRecorder(1u, 2u, session, 1_000, sink = sink)
        fun packet(ms: Long) = net.kigawa.vorelis.audio.RecordedPacket(3L, 5, (ms / 20).toInt(), 0, ms, 0L, ByteArray(4))
        recorder.append(packet(0))
        recorder.append(packet(1_000)) // rotates: segment 1 fails asynchronously
        recorder.append(packet(1_020))
        recorder.flush()
        assertTrue(done.get(), "flush must wait for the sink")
        assertEquals(listOf(2), handled)
        recorder.close()
    }
}
