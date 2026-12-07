package net.kigawa.vorelis.bot

import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Reports that a track's stream moved forward. Called on the packet-consuming thread for every
 * in-order packet, so implementations must be cheap and must never throw.
 *
 * [seqNo] is the RTP sequence number unwrapped to be monotonic within the recorder's lifetime
 * (16-bit wraps add 65536), so a plain greater-than comparison detects progress.
 */
internal fun interface SequenceProgress {
    fun advanced(trackId: UUID, seqNo: Long)
}

/**
 * Forwards sequence advances to [write], at most one write per track per [intervalNanos]. A failed
 * write pauses all writes for [backoffNanos] so a database outage does not stall packet ingestion.
 */
internal class ThrottledSequenceProgress(
    private val write: (trackId: UUID, seqNo: Long) -> Unit,
    private val intervalNanos: Long = 5_000_000_000L,
    private val backoffNanos: Long = 60_000_000_000L,
    private val clock: () -> Long = System::nanoTime,
) : SequenceProgress {
    private val log = LoggerFactory.getLogger(ThrottledSequenceProgress::class.java)
    private val lastWrite = ConcurrentHashMap<UUID, Long>()
    private val pausedUntil = AtomicLong(0)

    override fun advanced(trackId: UUID, seqNo: Long) {
        val now = clock()
        if (now < pausedUntil.get()) return
        val last = lastWrite[trackId]
        if (last != null && now - last < intervalNanos) return
        try {
            write(trackId, seqNo)
        } catch (failure: Exception) {
            pausedUntil.set(now + backoffNanos)
            log.warn("Could not report sequence progress ({})", failure.javaClass.simpleName)
            return
        }
        lastWrite[trackId] = now
    }
}
