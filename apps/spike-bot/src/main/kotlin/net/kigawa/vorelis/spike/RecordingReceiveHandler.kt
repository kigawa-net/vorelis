package net.kigawa.vorelis.spike

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.LongAdder
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.OpusPacket
import net.kigawa.vorelis.audio.RecordedPacket
import org.slf4j.Logger

internal class RecordingReceiveHandler(
    capacity: Int = 1024,
    private val startedAtNanos: Long = System.nanoTime(),
) : AudioReceiveHandler {
    private val queue = Channel<RecordedPacket>(capacity)
    val packets: ReceiveChannel<RecordedPacket> = queue
    private val sequences = SequenceTracker()
    private val users = ConcurrentHashMap.newKeySet<Long>()
    private val received = LongAdder()
    private val dropped = LongAdder()
    private val sequenceMissing = LongAdder()
    private val duplicates = LongAdder()
    private val outOfOrder = LongAdder()
    private val bytesWritten = LongAdder()

    override fun canReceiveEncoded() = true
    override fun canReceiveUser() = false
    override fun canReceiveCombined() = false

    override fun handleEncodedAudio(packet: OpusPacket) {
        val receivedAt = System.nanoTime()
        val sequence = packet.sequence.code
        val observed = sequences.observe(packet.userId, packet.ssrc, sequence)
        sequenceMissing.add(observed.missing.toLong())
        if (observed.duplicate) duplicates.increment()
        if (observed.outOfOrder) outOfOrder.increment()
        received.increment()
        users.add(packet.userId)

        val packetToWrite = RecordedPacket(
            packet.userId,
            packet.ssrc,
            sequence,
            packet.timestamp,
            TimeUnit.NANOSECONDS.toMillis(receivedAt - startedAtNanos),
            receivedAt,
            packet.opusAudio,
        )
        val offered = queue.trySend(packetToWrite)
        if (offered.isFailure && !offered.isClosed) dropped.increment()
    }

    fun close() {
        queue.close()
    }

    fun logStats(log: Logger) {
        val drops = dropped.sum()
        val gaps = sequenceMissing.sum()
        log.info(
            "received={} users={} dropped={} missing={} sequenceMissing={} duplicates={} outOfOrder={} bytesWritten={}",
            received.sum(), users.size, drops, gaps + drops,
            gaps, duplicates.sum(), outOfOrder.sum(), bytesWritten.sum(),
        )
    }

    fun countWritten(bytes: Int) {
        bytesWritten.add(bytes.toLong())
    }
}
