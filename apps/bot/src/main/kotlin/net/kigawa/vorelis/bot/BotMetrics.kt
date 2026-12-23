package net.kigawa.vorelis.bot

import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import net.kigawa.vorelis.metrics.MetricNames
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The bot records a single guild/channel, so none of these metrics carry identifiers as tags. */
internal class BotMetrics(
    registry: MeterRegistry = SimpleMeterRegistry(),
    bufferCapacity: Int = RecordingReceiveHandler.QUEUE_CAPACITY,
) {
    private val activeSessions = AtomicInteger()
    private val voiceConnections = AtomicInteger()
    private val buffered = AtomicInteger()
    private val spoolBytes = AtomicLong()

    private val packets = Counter.builder(MetricNames.AUDIO_PACKETS).description("Audio packets received").register(registry)
    private val dropped = Counter.builder(MetricNames.AUDIO_PACKETS_DROPPED)
        .description("Packets dropped because the recording buffer was full").register(registry)
    private val lost = Counter.builder(MetricNames.AUDIO_PACKET_LOSS)
        .description("Packets missing from the RTP sequence").register(registry)
    private val skipped = Counter.builder(MetricNames.SEGMENTS_SKIPPED)
        .description("Finished segments dropped because storing them failed").register(registry)
    private val leaseRenewFailures = Counter.builder(MetricNames.LEASE_RENEW_FAILURES)
        .description("Channel lease renewals rejected by an exception").register(registry)

    init {
        Gauge.builder(MetricNames.ACTIVE_SESSIONS, activeSessions) { it.get().toDouble() }
            .description("Recording sessions in progress").register(registry)
        Gauge.builder(MetricNames.VOICE_CONNECTIONS, voiceConnections) { it.get().toDouble() }
            .description("Connected voice channels").register(registry)
        Gauge.builder(MetricNames.RECORDING_BUFFER_USAGE_RATIO, buffered) { it.get().toDouble() / bufferCapacity }
            .description("Approximate fill ratio of the receive buffer").register(registry)
        Gauge.builder(MetricNames.SPOOL_BYTES, spoolBytes) { it.get().toDouble() }
            .description("Cumulative bytes written to the spool").register(registry)
    }

    private val reconnects = Counter.builder(MetricNames.VOICE_RECONNECTS).description("Voice reconnects").register(registry)
    private val voiceConnectFailures = Counter.builder(MetricNames.VOICE_CONNECT_FAILURES)
        .description("Voice connection attempts that ended before connecting").register(registry)

    fun sessionStarted() = activeSessions.incrementAndGet()
    fun sessionEnded() = activeSessions.decrementAndGet()
    fun voiceConnected() = voiceConnections.incrementAndGet()
    fun voiceReconnected() = reconnects.increment()
    fun voiceConnectFailed() = voiceConnectFailures.increment()
    fun voiceDisconnected() = voiceConnections.decrementAndGet()
    fun packetReceived() = packets.increment()
    fun packetDropped() = dropped.increment()
    fun segmentSkipped() = skipped.increment()
    fun leaseRenewFailed() = leaseRenewFailures.increment()
    fun packetsLost(count: Int) = lost.increment(count.toDouble())
    fun packetBuffered() = buffered.incrementAndGet()
    fun packetUnbuffered() = buffered.decrementAndGet()
    fun spooled(bytes: Int) = spoolBytes.addAndGet(bytes.toLong())
}
