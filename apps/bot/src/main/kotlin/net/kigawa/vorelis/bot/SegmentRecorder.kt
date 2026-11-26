package net.kigawa.vorelis.bot

import net.kigawa.vorelis.audio.OpusPackWriter
import net.kigawa.vorelis.audio.RecordedPacket
import net.kigawa.vorelis.storage.api.ObjectKey
import java.io.ByteArrayOutputStream
import java.util.UUID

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
    private val publish: (RecordedSegment) -> Unit,
) {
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
        val stream = Stream(packet.userId.toULong(), packet.ssrc.toUInt())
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
