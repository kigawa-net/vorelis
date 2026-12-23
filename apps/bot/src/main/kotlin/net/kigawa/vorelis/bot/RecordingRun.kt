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
import net.kigawa.vorelis.persistence.RecordingStatus.RECONNECTING
import net.kigawa.vorelis.persistence.RecordingStatus.RECORDING
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Drives one session. After RECORDING a lost voice connection moves it to RECONNECTING and [ReconnectController]
 * retries with backoff; the receive handler, recorder and session clock keep running so the recording continues
 * in the same session. The time without audio is stored through [recordGap] (session-relative milliseconds).
 */
internal class RecordingRun(
    val sessionId: UUID,
    private val recorder: SegmentRecorder,
    private val metrics: BotMetrics = BotMetrics(),
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val recordGap: (startMillis: Long, endMillis: Long) -> Unit = { _, _ -> },
    private val transition: (RecordingStatus, RecordingStatus) -> Boolean,
) {
    private val log = LoggerFactory.getLogger(RecordingRun::class.java)

    suspend fun run(
        stop: Deferred<Unit>,
        connected: Deferred<Unit>,
        disconnected: Deferred<Unit>,
        connect: () -> Unit,
        setReceiver: (RecordingReceiveHandler?) -> Unit,
        /** One reconnect try: returns the new connection-lost signal on success, null on failure. Null disables reconnecting. */
        reconnect: (suspend () -> Deferred<Unit>?)? = null,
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
            val joined = try {
                withTimeout(30_000) {
                    select<Boolean> {
                        stop.onAwait { false }
                        disconnected.onAwait { error("Voice connection failed") }
                        connected.onAwait { true }
                    }
                }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                log.error("Voice connection timed out for session {} after 30s", sessionId)
                throw timeout
            }
            if (!joined) {
                moveTo(FAILED)
                return
            }

            metrics.voiceConnected()
            voiceCounted = true
            moveTo(RECORDING)
            val handler = RecordingReceiveHandler(reconnectPolicy.nanoTime(), metrics)
            fun elapsedMillis() = TimeUnit.NANOSECONDS.toMillis(reconnectPolicy.nanoTime() - handler.startedAtNanos)
            val stoppedNormally = coroutineScope {
                val consumer = launch(Dispatchers.IO) {
                    for (packet in handler.packets) {
                        handler.packetConsumed()
                        recorder.append(packet)
                    }
                    try {
                        recorder.flush()
                    } finally {
                        recorder.close()
                    }
                }
                val stopped = try {
                    setReceiver(handler)
                    log.info("Recording session {}", sessionId)
                    var lost = disconnected
                    var result: Boolean
                    while (true) {
                        result = select {
                            stop.onAwait { true }
                            lost.onAwait { false }
                        }
                        if (result || reconnect == null) break
                        val lostAt = elapsedMillis()
                        moveTo(RECONNECTING)
                        log.warn("Voice connection lost in session {}; reconnecting", sessionId)
                        val outcome = ReconnectController(reconnectPolicy).recover(stop) {
                            val next = reconnect()
                            if (next != null) lost = next
                            next != null
                        }
                        saveGap(lostAt, maxOf(elapsedMillis(), lostAt + 1))
                        when (outcome) {
                            is ReconnectOutcome.Recovered -> {
                                metrics.voiceReconnected()
                                moveTo(RECORDING)
                                setReceiver(handler)
                                log.info("Voice reconnected in session {} after {} attempts", sessionId, outcome.attempts)
                            }
                            is ReconnectOutcome.Stopped -> { result = true; break }
                            is ReconnectOutcome.Exhausted -> {
                                // Everything recorded so far is kept and finalized; only the missing audio is lost.
                                log.error("Giving up on voice reconnect for session {} after {} attempts", sessionId, outcome.attempts)
                                result = true
                                break
                            }
                        }
                    }
                    result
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
            if (sessionCounted && !voiceCounted) metrics.voiceConnectFailed()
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

    private fun saveGap(startMillis: Long, endMillis: Long) {
        try {
            recordGap(startMillis, endMillis)
        } catch (failure: Exception) {
            log.error("Could not record a gap for session {} ({})", sessionId, failure.javaClass.simpleName)
        }
    }
}
