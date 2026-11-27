package net.kigawa.vorelis.bot

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.OpusPacket
import net.kigawa.vorelis.audio.RecordedPacket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder

internal class RecordingReceiveHandler(
    private val startedAtNanos: Long = System.nanoTime(),
    private val metrics: BotMetrics = BotMetrics(),
) : AudioReceiveHandler {
    private val queue = Channel<RecordedPacket>(QUEUE_CAPACITY)
    private val sequences = SequenceTracker()
    val packets: ReceiveChannel<RecordedPacket> = queue
    private val dropped = LongAdder()
    val droppedPackets: Long get() = dropped.sum()

    override fun canReceiveEncoded() = true
    override fun canReceiveUser() = false
    override fun canReceiveCombined() = false

    override fun handleEncodedAudio(packet: OpusPacket) {
        val receivedAt = System.nanoTime()
        offer(
            RecordedPacket(
                packet.userId, packet.ssrc, packet.sequence.code, packet.timestamp,
                TimeUnit.NANOSECONDS.toMillis(receivedAt - startedAtNanos),
                receivedAt, packet.opusAudio,
            ),
        )
    }

    fun offer(packet: RecordedPacket): Boolean {
        val result = queue.trySend(packet)
        if (!result.isClosed) {
            metrics.packetReceived()
            metrics.packetsLost(sequences.observe(packet.userId, packet.ssrc, packet.sequence).missing)
        }
        if (result.isSuccess) {
            metrics.packetBuffered()
        } else if (!result.isClosed) {
            dropped.increment()
            metrics.packetDropped()
        }
        return result.isSuccess
    }

    /** Call after taking a packet from [packets], so the buffer usage metric tracks the queue depth. */
    fun packetConsumed() = metrics.packetUnbuffered()

    fun close() {
        queue.close()
    }

    companion object {
        const val QUEUE_CAPACITY = 1024
    }
}
