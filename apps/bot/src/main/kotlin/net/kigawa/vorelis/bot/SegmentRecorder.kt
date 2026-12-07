package net.kigawa.vorelis.bot

import net.kigawa.vorelis.audio.OpusPackWriter
import net.kigawa.vorelis.audio.RecordedPacket
import net.kigawa.vorelis.storage.api.ObjectKey
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal data class RecordedSegment(
    val key: ObjectKey,
    val ssrc: UInt,
    val startMillis: Long,
    val endMillis: Long,
    val packetCount: Long,
    val bytes: ByteArray,
)

/** Where [SegmentRecorder] stores packet-loss gaps. Calls block, and are made from the consuming thread only. */
internal interface PacketGapSink {
    /** Returns the track of a speaker stream, creating it on first use. */
    fun trackFor(userId: ULong, ssrc: UInt): UUID

    fun record(trackId: UUID, startMillis: Long, endMillis: Long)
}

internal const val PACKET_LOSS_GAP = "packet.loss"
internal const val PACKET_MILLIS = 20L
internal const val DEFAULT_GAP_MIN_MILLIS = 100L

internal class SegmentRecorder(
    private val guildId: ULong,
    private val channelId: ULong,
    private val sessionId: UUID,
    private val segmentMillis: Long,
    private val consent: ConsentGate = ConsentGate.ALLOW_ALL,
    private val gaps: PacketGapSink? = null,
    private val gapMinMillis: Long = DEFAULT_GAP_MIN_MILLIS,
    /**
     * Receives the unwrapped sequence number of every in-order packet. The gap sink must be present
     * for tracks to resolve, so without one nothing is reported. Production always passes a sink.
     * Kept before [sink] so existing trailing-lambda callers keep working.
     */
    private val progress: SequenceProgress? = null,
    private val sink: SegmentSink,
) {
    private val log = LoggerFactory.getLogger(SegmentRecorder::class.java)
    private val discarded = AtomicLong()
    private val discardedUsers = mutableSetOf<ULong>()
    private val salt = UUID.randomUUID().toString()

    /** Packets dropped because their speaker has not consented. */
    val unconsentedPackets: Long get() = discarded.get()

    /** Distinct speakers that were dropped. */
    val unconsentedUsers: Int get() = synchronized(discardedUsers) { discardedUsers.size }

    private data class Stream(val userId: ULong, val ssrc: UInt)

    private class Segment(val key: ObjectKey, val openedAt: Long) {
        val bytes = ByteArrayOutputStream()
        val writer = OpusPackWriter(bytes)
        var startMillis = openedAt
        var endMillis = openedAt
        var packetCount = 0L

        fun append(packet: RecordedPacket) {
            writer.append(packet)
            startMillis = minOf(startMillis, packet.sessionMillis)
            endMillis = maxOf(endMillis, packet.sessionMillis)
            packetCount++
        }
    }

    private val active = mutableMapOf<Stream, Segment>()
    private val lastNumber = mutableMapOf<ULong, Int>()

    private class GapState(val trackId: UUID?) {
        var lastMillis = Long.MIN_VALUE
        var pendingStart = 0L
        var pendingEnd = 0L
        var hasPending = false
    }

    private val sequences = SequenceTracker()
    private val gapStates = mutableMapOf<Stream, GapState>()
    /** 16-bit RTP wraps per stream, so the reported sequence stays monotonic across them. */
    private val progressBase = mutableMapOf<Stream, Long>()
    private val progressLastRaw = mutableMapOf<Stream, Int>()

    init {
        require(segmentMillis > 0)
        require(gapMinMillis >= 0)
    }

    /** Observes the RTP sequence before the packet is written, turning forward jumps into (merged) gaps. */
    private fun observeGap(stream: Stream, packet: RecordedPacket) {
        val sink = gaps ?: return
        val state = gapStates.getOrPut(stream) {
            GapState(
                try {
                    sink.trackFor(stream.userId, stream.ssrc)
                } catch (failure: Exception) {
                    log.warn("Could not create the track for gap recording ({})", failure.javaClass.simpleName)
                    null
                },
            )
        }
        val observation = sequences.observe(packet.userId, packet.ssrc, packet.sequence)
        if (observation.duplicate || observation.outOfOrder) return
        reportProgress(stream, state.trackId, packet.sequence)
        val now = packet.sessionMillis
        val previous = state.lastMillis
        state.lastMillis = now
        val lost = observation.missing * PACKET_MILLIS
        if (observation.missing <= 0 || lost < gapMinMillis || previous == Long.MIN_VALUE) {
            // No new loss: a pending gap that can no longer be extended is final.
            if (state.hasPending && now > state.pendingEnd + gapMinMillis) writePending(state)
            return
        }
        val start = previous + PACKET_MILLIS
        val end = maxOf(now, start + lost)
        if (state.hasPending && start <= state.pendingEnd + gapMinMillis) {
            state.pendingStart = minOf(state.pendingStart, start)
            state.pendingEnd = maxOf(state.pendingEnd, end)
        } else {
            writePending(state)
            state.pendingStart = start
            state.pendingEnd = end
            state.hasPending = true
        }
    }

    /**
     * Forwards the packet's sequence to [progress], unwrapped so it stays monotonic across 16-bit
     * RTP wraps. A throwing hook must never break ingestion, so failures are logged once and dropped.
     */
    private var progressFailed = false

    private fun reportProgress(stream: Stream, trackId: UUID?, raw: Int) {
        val hook = progress ?: return
        val id = trackId ?: return
        val lastRaw = progressLastRaw[stream]
        if (lastRaw != null && raw < lastRaw && lastRaw - raw > 0x7fff) {
            progressBase[stream] = (progressBase[stream] ?: 0L) + 0x10000L
        }
        progressLastRaw[stream] = raw
        try {
            hook.advanced(id, (progressBase[stream] ?: 0L) + raw)
        } catch (failure: Exception) {
            if (!progressFailed) {
                progressFailed = true
                log.warn("Could not report sequence progress ({})", failure.javaClass.simpleName)
            }
        }
    }

    private fun writePending(state: GapState) {
        if (!state.hasPending) return
        state.hasPending = false
        val trackId = state.trackId ?: return
        try {
            gaps?.record(trackId, state.pendingStart, state.pendingEnd)
        } catch (failure: Exception) {
            log.warn("Could not record a packet-loss gap ({})", failure.javaClass.simpleName)
        }
    }

    fun append(packet: RecordedPacket) {
        val userId = packet.userId.toULong()
        if (!consent.isAllowed(userId)) {
            discardUnconsented(userId)
            return
        }
        val stream = Stream(userId, packet.ssrc.toUInt())
        observeGap(stream, packet)
        val current = active[stream]
        val segment = if (current != null && packet.sessionMillis - current.openedAt < segmentMillis) {
            current
        } else {
            if (current != null) flush(stream, current)
            // ObjectKey omits SSRC, so all streams for this user share the same sequence.
            val number = Math.incrementExact(lastNumber[stream.userId] ?: 0)
            val key = ObjectKey(guildId, channelId, sessionId, stream.userId, number)
            Segment(key, packet.sessionMillis).also {
                active[stream] = it
                lastNumber[stream.userId] = number
            }
        }
        segment.append(packet)
    }

    /** Drops the packet, and any audio of this user still buffered in memory (it was consented when recorded, but is no longer). */
    private fun discardUnconsented(userId: ULong) {
        discarded.incrementAndGet()
        val first = synchronized(discardedUsers) { discardedUsers.add(userId) }
        if (first) log.info("Discarding audio from a user without consent (user hash {})", hash(userId))
        for ((stream, segment) in active.toMap()) {
            if (stream.userId != userId) continue
            segment.writer.close()
            active.remove(stream)
        }
    }

    /** Log-safe, per-recorder pseudonym; the real ID is never written to logs. */
    private fun hash(userId: ULong): String =
        MessageDigest.getInstance("SHA-256").digest("$salt:$userId".toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }

    fun flush() {
        for (state in gapStates.values) writePending(state)
        for ((stream, segment) in active.toMap()) flush(stream, segment)
        sink.flush()
    }

    /** Releases the sink; call after the final [flush]. */
    fun close() = sink.close()

    private fun flush(stream: Stream, segment: Segment) {
        segment.writer.close()
        sink.submit(
            RecordedSegment(
                segment.key, stream.ssrc, segment.startMillis, segment.endMillis,
                segment.packetCount, segment.bytes.toByteArray(),
            ),
        )
        active.remove(stream)
    }
}
