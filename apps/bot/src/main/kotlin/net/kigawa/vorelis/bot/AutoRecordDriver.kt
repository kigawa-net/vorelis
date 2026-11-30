package net.kigawa.vorelis.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingStatus
import org.slf4j.LoggerFactory

/** What the driver needs from the recorder; [RecordingControl] provides it in production. */
internal interface AutoRecordTarget {
    fun state(): Pair<RecorderState, ULong?>
    fun start(channelId: ULong): Boolean
    suspend fun stop()
}

internal class ControlTarget(private val control: RecordingControl) : AutoRecordTarget {
    private val system = Actor(0u, canManage = true)

    override fun state(): Pair<RecorderState, ULong?> {
        val (channel, status) = control.active() ?: return RecorderState.IDLE to null
        return (if (status == RecordingStatus.RECORDING) RecorderState.RECORDING else RecorderState.CONNECTING) to channel
    }

    override fun start(channelId: ULong) = control.start(system, channelId) is StartResult.Started

    override suspend fun stop() {
        control.stop(system)
    }
}

/**
 * Runs [AutoRecordEngine] on a coroutine: one loop evaluates, performs the action, then sleeps until the engine's
 * next deadline or until a voice event wakes it. While a recording is running it also looks at the recorder every
 * [pollMillis] (it can end without a voice event), and every 500 ms while connecting.
 */
internal class AutoRecordDriver(
    scope: CoroutineScope,
    private val engine: AutoRecordEngine,
    private val target: AutoRecordTarget,
    private val nanoTime: () -> Long = System::nanoTime,
    private val pollMillis: Long = 5_000,
) {
    private val log = LoggerFactory.getLogger(AutoRecordDriver::class.java)
    private val lock = Any()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val job: Job = scope.launch { loop() }

    fun voiceChanged(channelId: ULong, userId: ULong, joined: Boolean, roleIds: Set<ULong> = emptySet()) {
        synchronized(lock) { if (joined) engine.enter(channelId, userId, roleIds) else engine.leave(channelId, userId) }
        wake.trySend(Unit)
    }

    /** The roles of a user in a voice channel changed. */
    fun rolesChanged(channelId: ULong, userId: ULong, roleIds: Set<ULong>) {
        synchronized(lock) { engine.updateRoles(channelId, userId, roleIds) }
        wake.trySend(Unit)
    }

    /** Current occupants (channel to user to role IDs) at startup. */
    fun snapshot(occupants: Map<ULong, Collection<ULong>>, roles: Map<ULong, Set<ULong>> = emptyMap()) {
        synchronized(lock) {
            occupants.forEach { (channel, users) -> users.forEach { engine.enter(channel, it, roles[it].orEmpty()) } }
        }
        wake.trySend(Unit)
    }

    fun setPolicies(policies: GuildPolicies) {
        synchronized(lock) { engine.setPolicies(policies) }
        wake.trySend(Unit)
    }

    fun close() = job.cancel()

    private suspend fun loop() {
        while (true) {
            val (state, channel) = target.state()
            val decision = synchronized(lock) { engine.evaluate(nanoTime(), state, channel) }
            try {
                when (val action = decision.action) {
                    is AutoAction.Join -> {
                        log.info("Auto-record: starting a recording in channel {}", action.channelId)
                        if (!target.start(action.channelId)) log.warn("Auto-record: the recording did not start")
                    }
                    AutoAction.Stop -> {
                        log.info("Auto-record: stopping the recording")
                        target.stop()
                    }
                    AutoAction.None -> Unit
                }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                log.error("Auto-record action failed ({})", failure.javaClass.simpleName)
            }
            var waitMillis: Long? = decision.nextCheckNanos?.let { ((it - nanoTime()).coerceAtLeast(0) + 999_999) / 1_000_000 }
            if (decision.action is AutoAction.Join || state != RecorderState.IDLE) {
                val poll = if (state == RecorderState.RECORDING) pollMillis else 500
                waitMillis = minOf(waitMillis ?: poll, poll)
            }
            if (waitMillis == null) wake.receive() else withTimeoutOrNull(waitMillis) { wake.receive() }
        }
    }
}
