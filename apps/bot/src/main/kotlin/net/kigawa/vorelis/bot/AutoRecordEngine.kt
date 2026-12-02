package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings

internal enum class RecorderState { IDLE, CONNECTING, RECORDING }

internal sealed interface AutoAction {
    data class Join(val channelId: ULong) : AutoAction
    data object Stop : AutoAction
    data object None : AutoAction
}

/** [nextCheckNanos] is the clock reading at which [AutoRecordEngine.evaluate] must be called again, or null for "on the next event". */
internal data class Decision(val action: AutoAction, val nextCheckNanos: Long? = null)

/**
 * Discord-independent state machine for the automatic recording policy. It never sleeps and never reads a clock:
 * every call receives the current time (a monotonic nanosecond reading), and the result says when to look again.
 * Not thread safe; callers serialize access.
 *
 * Rules, per channel with its effective policy ([GuildPolicies.forChannel]):
 *  - a channel is eligible when enabled, in Target Channels (empty = all) and not in Excluded Channels;
 *  - the bot itself and Excluded Users are never counted; when Allowed Roles is not empty, only members holding at
 *    one of those roles are counted (members are tracked with their role IDs, see [updateRoles]);
 *  - idle: an eligible channel with count >= Minimum Members for Start Delay without interruption => Join;
 *  - recording: count 0 for Stop Delay without interruption => Stop, whatever the channel's eligibility, so a
 *    manual recording also ends when its voice channel empties; Maximum Duration applies only to eligible channels;
 *  - after a recording ended (by this engine, by hand, or because starting failed) the channel is not auto-started
 *    again until it has dropped below Minimum Members once, so a manual or limit stop is not undone at once.
 */
internal class AutoRecordEngine(private val botUserId: ULong, policies: GuildPolicies = GuildPolicies(RecordingPolicySettings(), emptyMap())) {
    private var policies = policies
    private val members = HashMap<ULong, MutableMap<ULong, Set<ULong>>>()

    private class Candidate(val channelId: ULong, val sinceNanos: Long)

    private var candidate: Candidate? = null
    private var joinIssuedFor: ULong? = null
    private var stopIssued = false
    private var wasActive = false
    private var activeChannel: ULong? = null
    private var recordingSinceNanos: Long? = null
    private var emptySinceNanos: Long? = null
    private var suppressed: ULong? = null

    fun setPolicies(policies: GuildPolicies) {
        this.policies = policies
        candidate = null
        emptySinceNanos = null
    }

    /** Records who is in which channel without evaluating; use for the initial snapshot. */
    fun enter(channelId: ULong, userId: ULong, roleIds: Set<ULong> = emptySet()) {
        members.getOrPut(channelId) { HashMap() }[userId] = roleIds
    }

    /** Replaces the roles of a user who is in [channelId]; ignored for someone not tracked there. Does not evaluate. */
    fun updateRoles(channelId: ULong, userId: ULong, roleIds: Set<ULong>) {
        members[channelId]?.let { if (userId in it) it[userId] = roleIds }
    }

    /** A role change followed by an evaluation (the count may have changed). */
    fun onRolesChange(
        channelId: ULong, userId: ULong, roleIds: Set<ULong>, nowNanos: Long, recorder: RecorderState, recordingChannel: ULong?,
    ): Decision {
        updateRoles(channelId, userId, roleIds)
        return evaluate(nowNanos, recorder, recordingChannel)
    }

    fun leave(channelId: ULong, userId: ULong) {
        members[channelId]?.let {
            it.remove(userId)
            if (it.isEmpty()) members.remove(channelId)
        }
    }

    /** A voice state change followed by an evaluation. [joined] false means the user left [channelId]. */
    fun onVoiceChange(
        channelId: ULong, userId: ULong, joined: Boolean, nowNanos: Long, recorder: RecorderState, recordingChannel: ULong?,
        roleIds: Set<ULong> = emptySet(),
    ): Decision {
        if (joined) enter(channelId, userId, roleIds) else leave(channelId, userId)
        return evaluate(nowNanos, recorder, recordingChannel)
    }

    /** Channels that currently have people in them (candidates for the lease check). */
    fun occupiedChannels(): Set<ULong> = members.keys.toSet()

    fun countOf(channelId: ULong): Int = qualified(channelId, policies.forChannel(channelId))

    /** [unavailable]: channels another bot instance is recording; they are never chosen for a Join. */
    fun evaluate(nowNanos: Long, recorder: RecorderState, recordingChannel: ULong?, unavailable: Set<ULong> = emptySet()): Decision {
        trackRecorder(recorder, recordingChannel)
        suppressed?.let { if (!isEligible(it) || countOf(it) < policies.forChannel(it).minimumMembers) suppressed = null }
        return when (recorder) {
            RecorderState.IDLE -> evaluateIdle(nowNanos, unavailable)
            RecorderState.CONNECTING -> Decision(AutoAction.None)
            RecorderState.RECORDING -> evaluateRecording(nowNanos, recordingChannel)
        }
    }

    private fun trackRecorder(recorder: RecorderState, recordingChannel: ULong?) {
        if (recorder == RecorderState.IDLE) {
            // A run that ended, or a Join that never produced one, must not be repeated while people stay.
            if (wasActive) suppressed = activeChannel
            else joinIssuedFor?.let { suppressed = it }
            wasActive = false
            activeChannel = null
            joinIssuedFor = null
            stopIssued = false
            recordingSinceNanos = null
            emptySinceNanos = null
        } else {
            wasActive = true
            activeChannel = recordingChannel ?: activeChannel
            joinIssuedFor = null
        }
    }

    private fun evaluateIdle(now: Long, unavailable: Set<ULong>): Decision {
        val best = members.keys
            .filter { it != suppressed && it !in unavailable && isEligible(it) && countOf(it) >= policies.forChannel(it).minimumMembers }
            .maxWithOrNull(compareBy<ULong> { countOf(it) }.thenByDescending { it })
        if (best == null) {
            candidate = null
            return Decision(AutoAction.None)
        }
        val current = candidate?.takeIf { it.channelId == best } ?: Candidate(best, now).also { candidate = it }
        val dueAt = current.sinceNanos + seconds(policies.forChannel(best).startDelaySeconds)
        if (now - dueAt < 0) return Decision(AutoAction.None, dueAt)
        candidate = null
        joinIssuedFor = best
        return Decision(AutoAction.Join(best))
    }

    private fun evaluateRecording(now: Long, channel: ULong?): Decision {
        val since = recordingSinceNanos ?: now.also { recordingSinceNanos = it }
        if (channel == null || stopIssued) {
            emptySinceNanos = null
            return Decision(AutoAction.None)
        }
        val policy = policies.forChannel(channel)
        // 手動録音でも VC が無人になったら止める。最大時間は自動録音の対象チャンネルだけに適用する。
        val maxAt = if (isEligible(channel)) policy.maximumDurationSeconds?.let { since + seconds(it) } else null
        if (maxAt != null && now - maxAt >= 0) return stop()
        if (countOf(channel) > 0) {
            emptySinceNanos = null
            return Decision(AutoAction.None, maxAt)
        }
        val emptySince = emptySinceNanos ?: now.also { emptySinceNanos = it }
        val stopAt = emptySince + seconds(policy.stopDelaySeconds)
        if (now - stopAt >= 0) return stop()
        return Decision(AutoAction.None, if (maxAt != null && maxAt - stopAt < 0) maxAt else stopAt)
    }

    private fun stop(): Decision {
        stopIssued = true
        return Decision(AutoAction.Stop)
    }

    private fun isEligible(channelId: ULong): Boolean {
        val p = policies.forChannel(channelId)
        return p.enabled && channelId !in p.excludedChannels && (p.targetChannels.isEmpty() || channelId in p.targetChannels)
    }

    private fun qualified(channelId: ULong, p: RecordingPolicySettings): Int =
        members[channelId]?.count { (user, roles) ->
            user != botUserId && user !in p.excludedUsers && (p.allowedRoleIds.isEmpty() || roles.any { it in p.allowedRoleIds })
        } ?: 0

    private fun seconds(value: Long) = value * 1_000_000_000L
}
