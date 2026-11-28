package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.kigawa.vorelis.persistence.RecordingStatus
import org.slf4j.LoggerFactory
import java.util.UUID

/** The caller of a command. [canManage] means Manage Server or Administrator. */
internal data class Actor(val userId: ULong, val canManage: Boolean)

/** A session row that exists and is ready to run; [run] drives CONNECTING/RECORDING/FINALIZING. */
internal class PreparedRecording(
    val sessionId: UUID,
    val channelId: ULong,
    val run: suspend (stop: Deferred<Unit>) -> Unit,
)

internal class InvalidChannelException(message: String) : IllegalArgumentException(message)

internal sealed interface StartResult {
    data class Started(val sessionId: UUID, val channelId: ULong) : StartResult
    data class AlreadyRecording(val sessionId: UUID, val channelId: ULong, val status: RecordingStatus?) : StartResult
    data object Denied : StartResult
    data object InvalidChannel : StartResult
    data object Failed : StartResult
}

internal sealed interface StopResult {
    /** [finished] is false when the session had not wound down within the timeout. */
    data class Stopped(val sessionId: UUID, val finished: Boolean) : StopResult
    data object NotRecording : StopResult
    data object Denied : StopResult
}

internal sealed interface StatusResult {
    data class Idle(val consentedUsers: Int) : StatusResult
    data class Active(
        val sessionId: UUID, val channelId: ULong, val status: RecordingStatus?, val consentedUsers: Int,
    ) : StatusResult

    data object Denied : StatusResult
}

/**
 * Discord-independent start/stop/status. Only one recording runs at a time. The recording itself moves the
 * session through CONNECTING, RECORDING and FINALIZING in the database ([PreparedRecording.run]); this class
 * only decides whether a run may begin or end and who may ask.
 */
internal class RecordingControl(
    private val scope: CoroutineScope,
    private val defaultChannelId: ULong,
    private val consent: ConsentService,
    private val prepare: (channelId: ULong) -> PreparedRecording,
    private val statusOf: (UUID) -> RecordingStatus?,
    private val stopTimeoutMillis: Long = 30_000,
) {
    private val log = LoggerFactory.getLogger(RecordingControl::class.java)

    private class Entry(val recording: PreparedRecording, val stop: CompletableDeferred<Unit>) {
        lateinit var job: Job
    }

    private val lock = Any()
    private var current: Entry? = null

    fun start(actor: Actor, channelId: ULong? = null): StartResult {
        if (!actor.canManage) return StartResult.Denied
        synchronized(lock) {
            current?.let {
                return StartResult.AlreadyRecording(it.recording.sessionId, it.recording.channelId, statusOf(it.recording.sessionId))
            }
            // Consent is read again for every session so changes made elsewhere are never missed.
            consent.reload()
            val recording = try {
                prepare(channelId ?: defaultChannelId)
            } catch (invalid: InvalidChannelException) {
                return StartResult.InvalidChannel
            } catch (failure: Exception) {
                log.error("Could not prepare a recording ({})", failure.javaClass.simpleName)
                return StartResult.Failed
            }
            val entry = Entry(recording, CompletableDeferred())
            entry.job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    recording.run(entry.stop)
                } catch (failure: Exception) {
                    log.error("Recording session {} ended with an error ({})", recording.sessionId, failure.javaClass.simpleName)
                } finally {
                    synchronized(lock) { if (current === entry) current = null }
                }
            }
            current = entry
            entry.job.start()
            return StartResult.Started(recording.sessionId, recording.channelId)
        }
    }

    suspend fun stop(actor: Actor): StopResult {
        if (!actor.canManage) return StopResult.Denied
        val entry = synchronized(lock) { current } ?: return StopResult.NotRecording
        return StopResult.Stopped(entry.recording.sessionId, stopAndJoin(entry))
    }

    /** Process shutdown: stops any running recording without an authorization check. */
    suspend fun shutdown() {
        synchronized(lock) { current }?.let { stopAndJoin(it) }
    }

    /** The running session's channel and database status, or null when nothing is running. */
    fun active(): Pair<ULong, RecordingStatus?>? = synchronized(lock) { current }
        ?.let { it.recording.channelId to statusOf(it.recording.sessionId) }

    fun status(actor: Actor): StatusResult {
        if (!actor.canManage) return StatusResult.Denied
        val entry = synchronized(lock) { current } ?: return StatusResult.Idle(consent.grantedCount)
        return StatusResult.Active(
            entry.recording.sessionId, entry.recording.channelId,
            statusOf(entry.recording.sessionId), consent.grantedCount,
        )
    }

    private suspend fun stopAndJoin(entry: Entry): Boolean {
        entry.stop.complete(Unit)
        return withTimeoutOrNull(stopTimeoutMillis) { entry.job.join() } != null
    }
}
