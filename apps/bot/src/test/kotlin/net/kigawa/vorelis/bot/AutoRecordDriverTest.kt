package net.kigawa.vorelis.bot

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList

class AutoRecordDriverTest {
    private class FakeTarget : AutoRecordTarget {
        @Volatile var state: Pair<RecorderState, ULong?> = RecorderState.IDLE to null
        val log = CopyOnWriteArrayList<String>()
        override fun state() = state
        override fun start(channelId: ULong): Boolean {
            log += "start $channelId"
            state = RecorderState.RECORDING to channelId
            return true
        }
        override suspend fun stop() {
            log += "stop"
            state = RecorderState.IDLE to null
        }
    }

    private suspend fun await(target: FakeTarget, count: Int) {
        repeat(200) { if (target.log.size < count) delay(10) }
    }

    @Test
    fun `timers fire from the engine deadline without a busy loop`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val target = FakeTarget()
        val policies = GuildPolicies(RecordingPolicySettings(true, emptySet(), 1, 0, 0, emptySet(), emptySet(), null), emptyMap())
        val driver = AutoRecordDriver(scope, AutoRecordEngine(1u, policies), target, pollMillis = 20)
        driver.voiceChanged(10u, 5u, joined = true)
        await(target, 1)
        assertEquals(listOf("start 10"), target.log.toList())
        driver.voiceChanged(10u, 5u, joined = false)
        await(target, 2)
        assertEquals(listOf("start 10", "stop"), target.log.toList())
        delay(100)
        assertEquals(2, target.log.size)
        driver.close()
        scope.cancel()
    }

    @Test
    fun `initial snapshot starts a recording for people already present`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val target = FakeTarget()
        val policies = GuildPolicies(RecordingPolicySettings(true, setOf(10uL), 1, 0, 0, emptySet(), emptySet(), null), emptyMap())
        val driver = AutoRecordDriver(scope, AutoRecordEngine(1u, policies), target, pollMillis = 20)
        driver.snapshot(mapOf(10uL to listOf(5uL), 11uL to listOf(6uL)))
        await(target, 1)
        assertEquals(listOf("start 10"), target.log.toList())
        driver.close()
        scope.cancel()
    }

    @Test
    fun `snapshot roles decide who counts and a role change starts the recording`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val target = FakeTarget()
        val policies = GuildPolicies(
            RecordingPolicySettings(true, setOf(10uL), 1, 0, 0, emptySet(), emptySet(), null, setOf(100uL)), emptyMap(),
        )
        val driver = AutoRecordDriver(scope, AutoRecordEngine(1u, policies), target, pollMillis = 20)
        driver.snapshot(mapOf(10uL to listOf(5uL)), mapOf(5uL to setOf(200uL)))
        delay(200)
        assertEquals(emptyList<String>(), target.log.toList())
        driver.rolesChanged(10uL, 5uL, setOf(100uL))
        await(target, 1)
        assertEquals(listOf("start 10"), target.log.toList())
        driver.close()
        scope.cancel()
    }
}
