package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AutoRecordEngineTest {
    private val bot = 1uL
    private val sec = 1_000_000_000L
    private val ch = 10uL

    private fun policy(
        min: Int = 1, start: Long = 10, stop: Long = 30, max: Long? = null,
        targets: Set<ULong> = emptySet(), excludedChannels: Set<ULong> = emptySet(), excludedUsers: Set<ULong> = emptySet(),
        enabled: Boolean = true,
    ) = RecordingPolicySettings(enabled, targets, min, start, stop, excludedChannels, excludedUsers, max)

    private fun engine(settings: RecordingPolicySettings, overrides: Map<ULong, RecordingPolicySettings> = emptyMap()) =
        AutoRecordEngine(bot, GuildPolicies(settings, overrides))

    private fun AutoRecordEngine.join(user: ULong, at: Long, channel: ULong = ch, state: RecorderState = RecorderState.IDLE, rec: ULong? = null) =
        onVoiceChange(channel, user, true, at * sec, state, rec)

    private fun AutoRecordEngine.leave(user: ULong, at: Long, channel: ULong = ch, state: RecorderState = RecorderState.IDLE, rec: ULong? = null) =
        onVoiceChange(channel, user, false, at * sec, state, rec)

    private fun AutoRecordEngine.at(t: Long, state: RecorderState = RecorderState.IDLE, rec: ULong? = null) =
        evaluate(t * sec, state, rec)

    @Test
    fun `joins only after the start delay has elapsed and says when to look again`() {
        val e = engine(policy(start = 10))
        val first = e.join(5u, 100)
        assertEquals(AutoAction.None, first.action)
        assertEquals(110 * sec, first.nextCheckNanos)
        assertEquals(AutoAction.None, e.at(109).action)
        assertEquals(AutoAction.Join(ch), e.at(110).action)
    }

    @Test
    fun `a zero start delay joins immediately`() {
        assertEquals(AutoAction.Join(ch), engine(policy(start = 0)).join(5u, 0).action)
    }

    @Test
    fun `minimum members is required`() {
        val e = engine(policy(min = 2, start = 5))
        assertEquals(AutoAction.None, e.join(5u, 0).action)
        assertEquals(AutoAction.None, e.at(100).action)
        assertEquals(AutoAction.None, e.join(6u, 100).action)
        assertEquals(AutoAction.Join(ch), e.at(105).action)
    }

    @Test
    fun `a leave and rejoin resets the start timer`() {
        val e = engine(policy(start = 10))
        e.join(5u, 0)
        e.leave(5u, 6)
        assertEquals(AutoAction.None, e.at(10).action)
        e.join(5u, 8)
        assertEquals(AutoAction.None, e.at(15).action)
        assertEquals(AutoAction.Join(ch), e.at(18).action)
    }

    @Test
    fun `the bot and excluded users are not counted`() {
        val e = engine(policy(start = 0, excludedUsers = setOf(7u)))
        assertEquals(AutoAction.None, e.join(bot, 0).action)
        assertEquals(AutoAction.None, e.join(7u, 0).action)
        assertEquals(0, e.countOf(ch))
        assertEquals(AutoAction.Join(ch), e.join(8u, 0).action)
    }

    @Test
    fun `disabled, non-target and excluded channels do nothing`() {
        assertEquals(AutoAction.None, engine(policy(start = 0, enabled = false)).join(5u, 0).action)
        assertEquals(AutoAction.None, engine(policy(start = 0, targets = setOf(99u))).join(5u, 0).action)
        assertEquals(AutoAction.None, engine(policy(start = 0, excludedChannels = setOf(ch))).join(5u, 0).action)
        assertEquals(AutoAction.Join(ch), engine(policy(start = 0, targets = setOf(ch))).join(5u, 0).action)
        // Excluded wins over target.
        assertEquals(AutoAction.None, engine(policy(start = 0, targets = setOf(ch), excludedChannels = setOf(ch))).join(5u, 0).action)
    }

    @Test
    fun `a channel override replaces the guild default for that channel`() {
        val e = engine(policy(start = 100), mapOf(ch to policy(start = 0)))
        assertEquals(AutoAction.Join(ch), e.join(5u, 0).action)
        assertEquals(AutoAction.None, e.join(5u, 0, channel = 11u).action)
    }

    @Test
    fun `stops after the stop delay once the channel is empty`() {
        val e = engine(policy(start = 0, stop = 30))
        assertEquals(AutoAction.Join(ch), e.join(5u, 0).action)
        e.at(1, RecorderState.CONNECTING, ch)
        assertEquals(AutoAction.None, e.at(2, RecorderState.RECORDING, ch).action)
        val left = e.leave(5u, 100, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.None, left.action)
        assertEquals(130 * sec, left.nextCheckNanos)
        assertEquals(AutoAction.None, e.at(129, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.at(130, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `someone returning resets the stop timer`() {
        val e = engine(policy(start = 0, stop = 30))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        e.leave(5u, 100, state = RecorderState.RECORDING, rec = ch)
        e.join(5u, 120, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.None, e.at(131, RecorderState.RECORDING, ch).action)
        e.leave(5u, 140, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.None, e.at(169, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.at(170, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `only excluded users and the bot left counts as empty`() {
        val e = engine(policy(start = 0, stop = 5, excludedUsers = setOf(7u)))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        e.join(7u, 2, state = RecorderState.RECORDING, rec = ch)
        e.join(bot, 2, state = RecorderState.RECORDING, rec = ch)
        e.leave(5u, 10, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.Stop, e.at(15, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `maximum duration stops even when people stay, and the same people do not restart it`() {
        val e = engine(policy(start = 0, max = 60))
        e.join(5u, 0)
        val running = e.at(10, RecorderState.RECORDING, ch)
        assertEquals(70 * sec, running.nextCheckNanos)
        assertEquals(AutoAction.None, e.at(69, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.at(70, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.None, e.at(71, RecorderState.IDLE).action)
        assertEquals(AutoAction.None, e.at(500, RecorderState.IDLE).action)
        // Once the channel empties, the next visitor starts a recording again.
        e.leave(5u, 600)
        assertEquals(AutoAction.Join(ch), e.join(6u, 601).action)
    }

    @Test
    fun `a manual stop with people present is not undone`() {
        val e = engine(policy(start = 0))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        assertEquals(AutoAction.None, e.at(50, RecorderState.IDLE).action)
        assertEquals(AutoAction.None, e.at(60, RecorderState.IDLE).action)
    }

    @Test
    fun `no double join or double stop`() {
        val e = engine(policy(start = 0, stop = 0))
        assertEquals(AutoAction.Join(ch), e.join(5u, 0).action)
        assertEquals(AutoAction.None, e.at(0, RecorderState.CONNECTING, ch).action)
        assertEquals(AutoAction.None, e.at(1, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.leave(5u, 5, state = RecorderState.RECORDING, rec = ch).action)
        assertEquals(AutoAction.None, e.at(5, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.None, e.at(6, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.None, e.at(7, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `a join that did not produce a recording is not retried in a loop`() {
        val e = engine(policy(start = 0))
        assertEquals(AutoAction.Join(ch), e.join(5u, 0).action)
        assertEquals(AutoAction.None, e.at(1).action)
        assertEquals(AutoAction.None, e.at(2).action)
    }

    @Test
    fun `a manual recording stops after the stop delay once the channel is empty`() {
        val e = engine(policy(enabled = false, start = 0, stop = 30))
        e.join(5u, 0)
        assertEquals(AutoAction.None, e.at(1, RecorderState.RECORDING, ch).action)
        val left = e.leave(5u, 100, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.None, left.action)
        assertEquals(130 * sec, left.nextCheckNanos)
        assertEquals(AutoAction.None, e.at(129, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.at(130, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `a recording outside the auto policy keeps running while people remain`() {
        val e = engine(policy(start = 0, stop = 10, targets = setOf(99u)))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        assertEquals(AutoAction.None, e.at(10_000, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `an excluded channel is still stopped when empty`() {
        val e = engine(policy(start = 0, stop = 5, excludedChannels = setOf(ch)))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        e.leave(5u, 10, state = RecorderState.RECORDING, rec = ch)
        assertEquals(AutoAction.None, e.at(14, RecorderState.RECORDING, ch).action)
        assertEquals(AutoAction.Stop, e.at(15, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `maximum duration does not stop a manual recording outside the auto policy`() {
        val e = engine(policy(enabled = false, start = 0, max = 60))
        e.join(5u, 0)
        e.at(1, RecorderState.RECORDING, ch)
        assertEquals(AutoAction.None, e.at(10_000, RecorderState.RECORDING, ch).action)
    }

    @Test
    fun `the busiest eligible channel wins`() {
        val e = engine(policy(start = 0))
        e.enter(20u, 5u)
        e.enter(30u, 6u)
        e.enter(30u, 7u)
        assertEquals(AutoAction.Join(30u), e.at(0).action)
    }

    private fun roles(vararg ids: ULong) = ids.toSet()

    private fun rolePolicy(allowed: Set<ULong>, min: Int = 1, start: Long = 5, stop: Long = 5, excludedUsers: Set<ULong> = emptySet()) =
        policy(min = min, start = start, stop = stop, excludedUsers = excludedUsers).copy(allowedRoleIds = allowed)

    private fun AutoRecordEngine.joinWith(user: ULong, at: Long, r: Set<ULong>, state: RecorderState = RecorderState.IDLE, rec: ULong? = null) =
        onVoiceChange(ch, user, true, at * sec, state, rec, r)

    private fun AutoRecordEngine.setRoles(user: ULong, at: Long, r: Set<ULong>, state: RecorderState = RecorderState.IDLE, rec: ULong? = null) =
        onRolesChange(ch, user, r, at * sec, state, rec)

    @Test
    fun `empty allowed roles counts everyone regardless of roles`() {
        val e = engine(rolePolicy(emptySet(), start = 0))
        assertEquals(AutoAction.Join(ch), e.joinWith(5u, 0, roles(99u)).action)
        assertEquals(AutoAction.Join(ch), engine(rolePolicy(emptySet(), start = 0)).joinWith(5u, 0, emptySet()).action)
    }

    @Test
    fun `only holders of an allowed role are counted and the start delay uses that count`() {
        val e = engine(rolePolicy(roles(100u, 200u), min = 2, start = 5))
        assertEquals(AutoAction.None, e.joinWith(5u, 0, roles(100u)).action)
        assertEquals(AutoAction.None, e.joinWith(6u, 0, roles(300u)).action)
        assertEquals(AutoAction.None, e.joinWith(7u, 0, emptySet()).action)
        assertEquals(1, e.countOf(ch))
        assertEquals(AutoAction.None, e.at(50).action)
        assertEquals(AutoAction.None, e.joinWith(8u, 50, roles(300u, 200u)).action)
        assertEquals(2, e.countOf(ch))
        assertEquals(AutoAction.None, e.at(54).action)
        assertEquals(AutoAction.Join(ch), e.at(55).action)
    }

    @Test
    fun `the stop delay counts only allowed members`() {
        val e = engine(rolePolicy(roles(100u), stop = 10, start = 0))
        e.joinWith(5u, 0, roles(100u))
        e.joinWith(6u, 0, roles(300u))
        val rec = RecorderState.RECORDING
        assertEquals(AutoAction.None, e.at(1, rec, ch).action)
        e.onVoiceChange(ch, 5u, false, 20 * sec, rec, ch)
        assertEquals(AutoAction.None, e.at(29, rec, ch).action)
        assertEquals(AutoAction.Stop, e.at(30, rec, ch).action)
    }

    @Test
    fun `gaining an allowed role starts the countdown and losing it cancels it`() {
        val e = engine(rolePolicy(roles(100u), start = 5))
        e.joinWith(5u, 0, emptySet())
        assertEquals(AutoAction.None, e.at(100).action)
        assertEquals(5 * sec + 100 * sec, e.setRoles(5u, 100, roles(100u)).nextCheckNanos)
        assertEquals(AutoAction.None, e.setRoles(5u, 103, emptySet()).action)
        assertEquals(AutoAction.None, e.at(120).action)
        e.setRoles(5u, 130, roles(100u))
        assertEquals(AutoAction.Join(ch), e.at(135).action)
    }

    @Test
    fun `losing the last allowed role while recording stops after the stop delay and regaining it prevents that`() {
        val e = engine(rolePolicy(roles(100u), start = 0, stop = 10))
        val rec = RecorderState.RECORDING
        e.joinWith(5u, 0, roles(100u))
        e.at(1, rec, ch)
        e.setRoles(5u, 10, emptySet(), rec, ch)
        assertEquals(AutoAction.None, e.at(19, rec, ch).action)
        assertEquals(AutoAction.Stop, e.at(20, rec, ch).action)

        val f = engine(rolePolicy(roles(100u), start = 0, stop = 10))
        f.joinWith(5u, 0, roles(100u))
        f.at(1, rec, ch)
        f.setRoles(5u, 10, emptySet(), rec, ch)
        f.setRoles(5u, 15, roles(100u), rec, ch)
        assertEquals(AutoAction.None, f.at(40, rec, ch).action)
    }

    @Test
    fun `role updates for users who are not in the channel are ignored`() {
        val e = engine(rolePolicy(roles(100u), start = 0))
        assertEquals(AutoAction.None, e.setRoles(5u, 0, roles(100u)).action)
        assertEquals(0, e.countOf(ch))
    }

    @Test
    fun `excluded users and the bot stay uncounted even with an allowed role`() {
        val e = engine(rolePolicy(roles(100u), start = 0, excludedUsers = setOf(7u)))
        assertEquals(AutoAction.None, e.joinWith(bot, 0, roles(100u)).action)
        assertEquals(AutoAction.None, e.joinWith(7u, 0, roles(100u)).action)
        assertEquals(0, e.countOf(ch))
        assertEquals(AutoAction.Join(ch), e.joinWith(8u, 0, roles(100u)).action)
    }

    @Test
    fun `a rejoin replaces the stored roles`() {
        val e = engine(rolePolicy(roles(100u), start = 100))
        e.joinWith(5u, 0, roles(100u))
        e.leave(5u, 1)
        e.joinWith(5u, 2, emptySet())
        assertEquals(0, e.countOf(ch))
    }
}
