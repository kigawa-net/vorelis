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

internal class SegmentRecorder(
    private val guildId: ULong,
    private val channelId: ULong,
    private val sessionId: UUID,
    private val segmentMillis: Long,
    private val consent: ConsentGate = ConsentGate.ALLOW_ALL,
    private val publish: (RecordedSegment) -> Unit,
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

    init {
        require(segmentMillis > 0)
    }

    fun append(packet: RecordedPacket) {
        val userId = packet.userId.toULong()
        if (!consent.isAllowed(userId)) {
            discardUnconsented(userId)
            return
        }
        val stream = Stream(userId, packet.ssrc.toUInt())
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
        for ((stream, segment) in active.toMap()) flush(stream, segment)
    }

    private fun flush(stream: Stream, segment: Segment) {
        segment.writer.close()
        publish(
            RecordedSegment(
                segment.key, stream.ssrc, segment.startMillis, segment.endMillis,
                segment.packetCount, segment.bytes.toByteArray(),
            ),
        )
        active.remove(stream)
    }
}
