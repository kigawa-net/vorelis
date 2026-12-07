package net.kigawa.vorelis.bot

import net.kigawa.vorelis.audio.RecordedPacket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

class SequenceProgressTest {
    private val sessionId = UUID.randomUUID()
    private val segments = mutableListOf<RecordedSegment>()

    private class FakeSink : PacketGapSink {
        val tracks = mutableMapOf<Pair<ULong, UInt>, UUID>()
        override fun trackFor(userId: ULong, ssrc: UInt) = tracks.getOrPut(userId to ssrc) { UUID.randomUUID() }
        override fun record(trackId: UUID, startMillis: Long, endMillis: Long) = Unit
    }

    private fun pkt(seq: Int, millis: Long, user: Long = 3, ssrc: Int = 1) =
        RecordedPacket(user, ssrc, seq, seq * 960, millis, millis * 1_000_000, byteArrayOf(1))

    private fun recorder(sink: FakeSink, progress: SequenceProgress?) =
        SegmentRecorder(1u, 2u, sessionId, 60_000, ConsentGate.ALLOW_ALL, sink, 100, progress = progress) {
            segments.add(it)
        }

    @Test
    fun `in-order packets report their sequence, duplicates and out-of-order do not`() {
        val sink = FakeSink()
        val reported = mutableListOf<Pair<UUID, Long>>()
        val r = recorder(sink, SequenceProgress { trackId, seqNo -> reported.add(trackId to seqNo) })
        r.append(pkt(10, 0))
        r.append(pkt(11, 20))
        r.append(pkt(11, 40)) // duplicate
        r.append(pkt(10, 60)) // out of order (already seen)
        r.append(pkt(14, 80))
        val track = sink.tracks.values.single()
        // Every in-order packet reports, including the first one that opens the stream.
        assertEquals(listOf(track to 10L, track to 11L, track to 14L), reported)
    }

    @Test
    fun `a 16-bit wrap keeps the reported sequence monotonic`() {
        val sink = FakeSink()
        val reported = mutableListOf<Long>()
        val r = recorder(sink, SequenceProgress { _, seqNo -> reported.add(seqNo) })
        r.append(pkt(65534, 0))
        r.append(pkt(65535, 20))
        r.append(pkt(0, 40))
        r.append(pkt(1, 60))
        assertEquals(listOf(65534L, 65535L, 65536L, 65537L), reported)
    }

    @Test
    fun `a throwing hook does not break ingestion`() {
        val sink = FakeSink()
        var calls = 0
        val r = recorder(sink, SequenceProgress { _, _ -> calls++; error("database down") })
        r.append(pkt(10, 0))
        r.append(pkt(11, 20))
        r.flush()
        assertEquals(2, calls)
        assertEquals(1, segments.size)
        assertEquals(2L, segments.single().packetCount)
    }

    @Test
    fun `nothing is reported without a gap sink to resolve tracks`() {
        val reported = mutableListOf<Pair<UUID, Long>>()
        val r = SegmentRecorder(1u, 2u, sessionId, 60_000, progress = SequenceProgress { a, b -> reported.add(a to b) }) {
            segments.add(it)
        }
        r.append(pkt(10, 0))
        r.append(pkt(11, 20))
        assertTrue(reported.isEmpty())
    }

    @Test
    fun `throttling writes at most once per interval and backs off on failure`() {
        val now = AtomicLong(0)
        val writes = mutableListOf<Pair<UUID, Long>>()
        val track = UUID.randomUUID()
        var fail = false
        val progress = ThrottledSequenceProgress(
            write = { id, seq ->
                if (fail) error("database down")
                writes.add(id to seq)
            },
            intervalNanos = 5_000_000_000L,
            backoffNanos = 60_000_000_000L,
            clock = now::get,
        )
        progress.advanced(track, 1)
        progress.advanced(track, 2) // throttled
        assertEquals(listOf(track to 1L), writes)
        now.addAndGet(5_000_000_000L)
        progress.advanced(track, 3)
        assertEquals(listOf(track to 1L, track to 3L), writes)

        fail = true
        now.addAndGet(5_000_000_000L)
        progress.advanced(track, 4) // fails, starts the backoff
        fail = false
        now.addAndGet(5_000_000_000L)
        progress.advanced(track, 5) // still inside the backoff
        assertEquals(listOf(track to 1L, track to 3L), writes)
        now.addAndGet(60_000_000_000L)
        progress.advanced(track, 6)
        assertEquals(listOf(track to 1L, track to 3L, track to 6L), writes)
    }
}
