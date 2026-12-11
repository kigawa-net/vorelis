package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
    /** Undoes [prepare][RecordingControl] when the run never starts (e.g. the channel lease is held elsewhere). */
    val discard: () -> Unit = {},
    val run: suspend (stop: Deferred<Unit>) -> Unit,
)

internal class InvalidChannelException(message: String) : IllegalArgumentException(message)

internal sealed interface StartResult {
    data class Started(val sessionId: UUID, val channelId: ULong) : StartResult
    data class AlreadyRecording(val sessionId: UUID, val channelId: ULong, val status: RecordingStatus?) : StartResult
    /** Another bot instance holds the recording lease of the channel. */
    data object LeasedElsewhere : StartResult
    data object Denied : StartResult
    /** 明示も既定も無く、実行者の VC も取得できない。 */
    data object NoChannel : StartResult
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
    private val defaultChannelId: ULong?,
    private val consent: ConsentService,
    private val prepare: (channelId: ULong) -> PreparedRecording,
    private val statusOf: (UUID) -> RecordingStatus?,
    private val stopTimeoutMillis: Long = 30_000,
    private val leases: LeaseGate = LeaseGate.None,
    private val onLeaseRenewFailed: () -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(RecordingControl::class.java)

    private class Entry(val recording: PreparedRecording, val stop: CompletableDeferred<Unit>) {
        lateinit var job: Job
    }

    private val lock = Any()
    private var current: Entry? = null

    fun start(actor: Actor, channelId: ULong? = null, memberChannelId: ULong? = null): StartResult {
        // 開始は「サーバー管理」または「VC に在室していること」で許可する。
        // 停止・状態確認・ポリシー変更は従来どおり canManage のみ。
        // 一般ユーザーは自分の VC だけを対象にできる（channel オプションは管理者のみ）。
        if (!actor.canManage && (channelId != null || memberChannelId == null)) return StartResult.Denied
        // 明示 > 実行者の参加 VC > 既定 の順。"VC に入ってコマンド" で設定なしでも開始できる。
        val resolvedChannel = channelId ?: memberChannelId ?: defaultChannelId
            ?: return StartResult.NoChannel
        synchronized(lock) {
            current?.let {
                return StartResult.AlreadyRecording(it.recording.sessionId, it.recording.channelId, statusOf(it.recording.sessionId))
            }
            // Consent is read again for every session so changes made elsewhere are never missed.
            consent.reload()
            val recording = try {
                prepare(resolvedChannel)
            } catch (invalid: InvalidChannelException) {
                return StartResult.InvalidChannel
            } catch (failure: Exception) {
                log.error("Could not prepare a recording ({})", failure.javaClass.simpleName)
                return StartResult.Failed
            }
            // The lease is taken before anything connects; two processes never record one channel.
            val leased = try {
                leases.acquire(recording.sessionId)
            } catch (failure: Exception) {
                log.error("Could not acquire the recording lease ({})", failure.javaClass.simpleName)
                runCatching { recording.discard() }
                return StartResult.Failed
            }
            if (!leased) {
                runCatching { recording.discard() }
                return StartResult.LeasedElsewhere
            }
            val entry = Entry(recording, CompletableDeferred())
            entry.job = scope.launch(start = CoroutineStart.LAZY) {
                val heartbeat = launch { heartbeat(recording.sessionId, entry.stop) }
                try {
                    recording.run(entry.stop)
                } catch (failure: Exception) {
                    log.error("Recording session {} ended with an error ({})", recording.sessionId, failure.javaClass.simpleName)
                } finally {
                    heartbeat.cancel()
                    try {
                        leases.release(recording.sessionId)
                    } catch (failure: Exception) {
                        log.warn("Could not release the recording lease ({})", failure.javaClass.simpleName)
                    }
                    synchronized(lock) { if (current === entry) current = null }
                }
            }
            current = entry
            entry.job.start()
            return StartResult.Started(recording.sessionId, recording.channelId)
        }
    }

    /** 開始と同じ基準で停止できる（サーバー管理、または VC に在室）。 */
    suspend fun stop(actor: Actor, memberChannelId: ULong? = null): StopResult {
        if (!actor.canManage && memberChannelId == null) return StopResult.Denied
        val entry = synchronized(lock) { current } ?: return StopResult.NotRecording
        return StopResult.Stopped(entry.recording.sessionId, stopAndJoin(entry))
    }

    /**
     * Signals a stop without waiting for the session to wind down. Interactive commands use this so the Discord
     * reply is not held up by finalization (spool flush, job enqueue); the recording job keeps running in [scope].
     */
    fun requestStop(actor: Actor, memberChannelId: ULong? = null): StopResult {
        if (!actor.canManage && memberChannelId == null) return StopResult.Denied
        val entry = synchronized(lock) { current } ?: return StopResult.NotRecording
        entry.stop.complete(Unit)
        return StopResult.Stopped(entry.recording.sessionId, false)
    }

    /** Process shutdown: stops any running recording without an authorization check. */
    suspend fun shutdown() {
        synchronized(lock) { current }?.let { stopAndJoin(it) }
    }

    /** Which of [channelIds] another instance holds the lease of. */
    fun heldElsewhere(channelIds: Set<ULong>): Set<ULong> = leases.heldElsewhere(channelIds)

    /** The running session's channel and database status, or null when nothing is running. */
    fun active(): Pair<ULong, RecordingStatus?>? = synchronized(lock) { current }
        ?.let { it.recording.channelId to statusOf(it.recording.sessionId) }

    /** The running session's voice channel and session ID, or null when nothing is running. */
    fun activeSession(): Pair<ULong, UUID>? = synchronized(lock) { current }
        ?.let { it.recording.channelId to it.recording.sessionId }

    fun status(actor: Actor): StatusResult {
        if (!actor.canManage) return StatusResult.Denied
        val entry = synchronized(lock) { current } ?: return StatusResult.Idle(consent.grantedCount)
        return StatusResult.Active(
            entry.recording.sessionId, entry.recording.channelId,
            statusOf(entry.recording.sessionId), consent.grantedCount,
        )
    }

    /**
     * Keeps the lease alive every [LeaseGate.renewIntervalMillis]. A refused renewal, or errors lasting a whole lease
     * period, mean another instance may take the channel: the recording is stopped (and so finalized) right away.
     */
    private suspend fun heartbeat(sessionId: UUID, stop: CompletableDeferred<Unit>) {
        var lastOkNanos = System.nanoTime()
        while (true) {
            delay(leases.renewIntervalMillis)
            val renewed = try {
                leases.renew(sessionId)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                log.warn("Could not renew the recording lease ({})", failure.javaClass.simpleName)
                onLeaseRenewFailed()
                if (System.nanoTime() - lastOkNanos < leases.ttlMillis * 1_000_000L) continue
                false
            }
            if (renewed) {
                lastOkNanos = System.nanoTime()
                continue
            }
            log.error("Recording lease of session {} was lost; stopping the recording", sessionId)
            stop.complete(Unit)
            return
        }
    }

    private suspend fun stopAndJoin(entry: Entry): Boolean {
        entry.stop.complete(Unit)
        return withTimeoutOrNull(stopTimeoutMillis) { entry.job.join() } != null
    }
}
