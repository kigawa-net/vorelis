package net.kigawa.vorelis.bot

import net.kigawa.vorelis.audio.RecordedPacket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class PacketGapTest {
    private data class Gap(val trackId: UUID, val start: Long, val end: Long)

    private class FakeSink(var failRecord: Boolean = false) : PacketGapSink {
        val tracks = mutableMapOf<Pair<ULong, UInt>, UUID>()
        val gaps = mutableListOf<Gap>()
        override fun trackFor(userId: ULong, ssrc: UInt) = tracks.getOrPut(userId to ssrc) { UUID.randomUUID() }
        override fun record(trackId: UUID, startMillis: Long, endMillis: Long) {
            if (failRecord) error("database down")
            gaps.add(Gap(trackId, startMillis, endMillis))
        }
    }

    private val sink = FakeSink()
    private val segments = mutableListOf<RecordedSegment>()
    private fun recorder(min: Long = 100) =
        SegmentRecorder(1u, 2u, UUID.randomUUID(), 60_000, ConsentGate.ALLOW_ALL, sink, min) { segments.add(it) }

    private fun pkt(seq: Int, millis: Long, user: Long = 3, ssrc: Int = 1) =
        RecordedPacket(user, ssrc, seq, seq * 960, millis, millis * 1_000_000, byteArrayOf(1))

    @Test
    fun `a sequence jump records one gap on the track`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(2, 20))
        r.append(pkt(10, 200)) // 7 lost = 140 ms
        r.flush()
        assertEquals(listOf(Gap(sink.tracks.values.single(), 40, 200)), sink.gaps)
    }

    @Test
    fun `an early receive time still yields the lost duration`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(8, 60)) // 6 lost = 120 ms but arrived "early"
        r.flush()
        assertEquals(listOf(20L to 140L), sink.gaps.map { it.start to it.end })
    }

    @Test
    fun `gaps shorter than the threshold are ignored`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(5, 80)) // 3 lost = 60 ms
        r.append(pkt(10, 180)) // 4 lost = 80 ms
        r.flush()
        assertTrue(sink.gaps.isEmpty())
        val strict = recorder(0)
        strict.append(pkt(1, 0, user = 9))
        strict.append(pkt(3, 40, user = 9))
        strict.flush()
        assertEquals(1, sink.gaps.size)
    }

    @Test
    fun `duplicates and reordering are not gaps`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(2, 20))
        r.append(pkt(2, 25))
        r.append(pkt(1, 30))
        r.append(pkt(3, 40))
        r.flush()
        assertTrue(sink.gaps.isEmpty())
    }

    @Test
    fun `consecutive losses merge into one gap`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(8, 140)) // lost 20..140
        r.append(pkt(15, 280)) // lost 160..280, within threshold of the previous end
        r.append(pkt(16, 300))
        r.flush()
        assertEquals(listOf(20L to 280L), sink.gaps.map { it.start to it.end })
    }

    @Test
    fun `distant losses stay separate and a pending gap is written once it cannot grow`() {
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(8, 140))
        for (i in 9..30) r.append(pkt(i, 140 + (i - 8) * 20L))
        assertEquals(1, sink.gaps.size) // written before flush
        r.append(pkt(40, 800))
        r.flush()
        assertEquals(2, sink.gaps.size)
    }

    @Test
    fun `streams are independent`() {
        val r = recorder()
        r.append(pkt(1, 0, user = 3))
        r.append(pkt(1, 0, user = 4))
        r.append(pkt(10, 180, user = 3))
        r.append(pkt(2, 20, user = 4))
        r.flush()
        assertEquals(2, sink.tracks.size)
        val gap = sink.gaps.single()
        assertEquals(sink.tracks[3uL to 1u], gap.trackId)
    }

    @Test
    fun `recording continues when gap storage fails`() {
        sink.failRecord = true
        val r = recorder()
        r.append(pkt(1, 0))
        r.append(pkt(10, 180))
        r.append(pkt(11, 200))
        r.flush()
        assertEquals(1, segments.size)
        assertEquals(3L, segments.single().packetCount)
    }
}
