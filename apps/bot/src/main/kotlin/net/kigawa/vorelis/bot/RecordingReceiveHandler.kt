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
) : AudioReceiveHandler {
    private val queue = Channel<RecordedPacket>(1024)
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
        if (result.isFailure && !result.isClosed) dropped.increment()
        return result.isSuccess
    }

    fun close() {
        queue.close()
    }
}
