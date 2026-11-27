package net.kigawa.vorelis.bot

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.RecordingStatus.CONNECTING
import net.kigawa.vorelis.persistence.RecordingStatus.FAILED
import net.kigawa.vorelis.persistence.RecordingStatus.FINALIZING
import net.kigawa.vorelis.persistence.RecordingStatus.IDLE
import net.kigawa.vorelis.persistence.RecordingStatus.RECORDING
import org.slf4j.LoggerFactory
import java.util.UUID

internal class RecordingRun(
    val sessionId: UUID,
    private val recorder: SegmentRecorder,
    private val metrics: BotMetrics = BotMetrics(),
    private val transition: (RecordingStatus, RecordingStatus) -> Boolean,
) {
    private val log = LoggerFactory.getLogger(RecordingRun::class.java)

    suspend fun run(
        stop: Deferred<Unit>,
        connected: Deferred<Unit>,
        disconnected: Deferred<Unit>,
        connect: () -> Unit,
        setReceiver: (RecordingReceiveHandler?) -> Unit,
    ) {
        var status = IDLE
        var sessionCounted = false
        var voiceCounted = false
        fun moveTo(next: RecordingStatus) {
            check(transition(status, next)) { "Recording state changed unexpectedly" }
            status = next
        }

        try {
            moveTo(CONNECTING)
            metrics.sessionStarted()
            sessionCounted = true
            if (!stop.isCompleted) connect()
            val joined = withTimeout(30_000) {
                select {
                    stop.onAwait { false }
                    disconnected.onAwait { error("Voice connection failed") }
                    connected.onAwait { true }
                }
            }
            if (!joined) {
                moveTo(FAILED)
                return
            }

            metrics.voiceConnected()
            voiceCounted = true
            moveTo(RECORDING)
            val handler = RecordingReceiveHandler(metrics = metrics)
            val stoppedNormally = coroutineScope {
                val consumer = launch(Dispatchers.IO) {
                    for (packet in handler.packets) {
                        handler.packetConsumed()
                        recorder.append(packet)
                    }
                    recorder.flush()
                }
                val stopped = try {
                    setReceiver(handler)
                    log.info("Recording session {}", sessionId)
                    select {
                        stop.onAwait { true }
                        disconnected.onAwait { false }
                    }
                } finally {
                    try {
                        setReceiver(null)
                    } finally {
                        handler.close()
                    }
                }
                consumer.join()
                stopped
            }
            log.info("Stopped receiving for session {} with {} dropped packets", sessionId, handler.droppedPackets)
            if (recorder.unconsentedPackets > 0) {
                log.info(
                    "Session {} discarded {} packets from {} users without consent",
                    sessionId, recorder.unconsentedPackets, recorder.unconsentedUsers,
                )
            }
            check(stoppedNormally) { "Voice connection lost" }
            moveTo(FINALIZING)
            log.info("Queued finalization for session {}", sessionId)
        } catch (failure: Exception) {
            try {
                moveTo(FAILED)
            } catch (transitionFailure: Exception) {
                log.error("Could not mark session {} failed ({})", sessionId, transitionFailure.javaClass.simpleName)
            }
            throw failure
        } finally {
            if (voiceCounted) metrics.voiceDisconnected()
            if (sessionCounted) metrics.sessionEnded()
        }
    }
}
