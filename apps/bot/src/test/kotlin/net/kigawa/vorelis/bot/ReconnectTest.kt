package net.kigawa.vorelis.bot

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.metrics.MetricNames
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

class ReconnectTest {
    private class Harness(
        attempts: Int = 10,
        initialMillis: Long = 2_000,
        sleepFn: (Harness) -> suspend (Long) -> Unit = { h -> { ms -> h.delays.add(ms); h.clockMillis += ms } },
    ) {
        val sessionId: UUID = UUID.randomUUID()
        val registry = SimpleMeterRegistry()
        val delays = mutableListOf<Long>()
        val states = mutableListOf<String>()
        val gaps = mutableListOf<Pair<Long, Long>>()
        val stop = CompletableDeferred<Unit>()
        var clockMillis = 1_000_000L
        val policy = ReconnectPolicy(
            attempts, initialMillis, sleep = sleepFn(this), nanoTime = { clockMillis * 1_000_000 },
        )
        val run = RecordingRun(
            sessionId, SegmentRecorder(1u, 2u, sessionId, 60_000) { error("Unexpected segment") },
            BotMetrics(registry), policy, { start, end -> gaps.add(start to end) },
        ) { expected, next ->
            states.add("$expected->$next")
            true
        }
        val reconnects get() = registry.counter(MetricNames.VOICE_RECONNECTS).count()
    }

    private suspend fun Harness.drive(
        attachCommands: (call: Int, lost: CompletableDeferred<Unit>) -> Unit,
        attempt: suspend (n: Int) -> Boolean,
    ) {
        val connected = CompletableDeferred<Unit>()
        val firstLost = CompletableDeferred<Unit>()
        val lostSignals = mutableListOf(firstLost)
        var attempts = 0
        var attaches = 0
        run.run(
            stop, connected, firstLost,
            connect = { connected.complete(Unit) },
            setReceiver = { handler ->
                if (handler != null) attachCommands(++attaches, lostSignals.last())
            },
            reconnect = {
                if (attempt(++attempts)) CompletableDeferred<Unit>().also { lostSignals.add(it) } else null
            },
        )
    }

    @Test
    fun `disconnect then successful reconnect returns to RECORDING with one gap`() = runBlocking {
        val h = Harness()
        var tries = 0
        h.drive({ call, lost -> if (call == 1) lost.complete(Unit) else h.stop.complete(Unit) }) { tries = it; it == 3 }
        assertEquals(3, tries)
        assertEquals(listOf(2_000L, 4_000L, 8_000L), h.delays)
        assertEquals(
            listOf(
                "IDLE->CONNECTING", "CONNECTING->RECORDING", "RECORDING->RECONNECTING",
                "RECONNECTING->RECORDING", "RECORDING->FINALIZING",
            ),
            h.states,
        )
        assertEquals(listOf(0L to 14_000L), h.gaps)
        assertEquals(1.0, h.reconnects)
    }

    @Test
    fun `repeated failures back off exponentially up to the cap then finalize`() = runBlocking {
        val h = Harness(attempts = 8)
        var tries = 0
        h.drive({ _, lost -> lost.complete(Unit) }) { tries = it; false }
        assertEquals(8, tries)
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L, 60_000L), h.delays)
        assertEquals(
            listOf("IDLE->CONNECTING", "CONNECTING->RECORDING", "RECORDING->RECONNECTING", "RECONNECTING->FINALIZING"),
            h.states,
        )
        assertEquals(listOf(0L to 242_000L), h.gaps)
        assertEquals(0.0, h.reconnects)
    }

    @Test
    fun `stop while waiting to reconnect finalizes without further attempts`() = runBlocking {
        lateinit var h: Harness
        h = Harness(sleepFn = { harness -> { ms -> harness.delays.add(ms); harness.stop.complete(Unit); awaitCancellation() } })
        var tries = 0
        h.drive({ _, lost -> lost.complete(Unit) }) { tries = it; false }
        assertEquals(0, tries)
        assertEquals(listOf(2_000L), h.delays)
        assertEquals(
            listOf("IDLE->CONNECTING", "CONNECTING->RECORDING", "RECORDING->RECONNECTING", "RECONNECTING->FINALIZING"),
            h.states,
        )
        assertEquals(1, h.gaps.size)
    }

    @Test
    fun `each disconnect records its own gap`() = runBlocking {
        val h = Harness()
        h.drive({ call, lost -> if (call < 3) lost.complete(Unit) else h.stop.complete(Unit) }) { true }
        assertEquals(2, h.gaps.size)
        assertEquals(2.0, h.reconnects)
        assertEquals(listOf(2_000L, 2_000L), h.delays)
        assertEquals(listOf(0L to 2_000L, 2_000L to 4_000L), h.gaps)
        assertEquals(2, h.states.count { it == "RECORDING->RECONNECTING" })
    }

    @Test
    fun `an attempt that throws counts as a failure`() = runBlocking {
        val h = Harness(attempts = 2)
        h.drive({ _, lost -> lost.complete(Unit) }) { error("boom") }
        assertEquals(listOf(2_000L, 4_000L), h.delays)
        assertEquals("RECONNECTING->FINALIZING", h.states.last())
    }

    @Test
    fun `without a reconnect function a lost connection still fails the session`() {
        val h = Harness()
        val connected = CompletableDeferred<Unit>()
        val lost = CompletableDeferred<Unit>()
        assertThrows<IllegalStateException> {
            runBlocking {
                h.run.run(
                    h.stop, connected, lost,
                    connect = { connected.complete(Unit) },
                    setReceiver = { if (it != null) lost.complete(Unit) },
                )
            }
        }
        assertEquals("RECORDING->FAILED", h.states.last())
    }

    @Test
    fun `backoff doubles from the initial delay and is capped`() {
        val policy = ReconnectPolicy(initialMillis = 2_000)
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L), (1..7).map(policy::backoffMillis))
        assertEquals(60_000L, policy.backoffMillis(500))
    }

    @Test
    fun `zero attempts gives up immediately`() = runBlocking {
        val outcome = ReconnectController(ReconnectPolicy(attempts = 0)).recover(CompletableDeferred()) { true }
        assertTrue(outcome is ReconnectOutcome.Exhausted)
    }

    @Test
    fun `reconnect settings come from the environment`() {
        val base = mapOf(
            "VORELIS_TOKEN" to "t", "VORELIS_GUILD_ID" to "1", "VORELIS_CHANNEL_ID" to "2",
            "VORELIS_DB_NAME" to "db", "VORELIS_DB_USER" to "u", "VORELIS_DB_PASSWORD" to "p",
        )
        val defaults = BotConfig.fromEnvironment(base)
        assertEquals(10, defaults.reconnectAttempts)
        assertEquals(2_000L, defaults.reconnectInitialMillis)
        val custom = BotConfig.fromEnvironment(base + ("VORELIS_RECONNECT_ATTEMPTS" to "3") + ("VORELIS_RECONNECT_INITIAL_MS" to "500"))
        assertEquals(3, custom.reconnectAttempts)
        assertEquals(500L, custom.reconnectInitialMillis)
        for (bad in listOf("x", "-1", "")) {
            assertThrows<IllegalArgumentException> { BotConfig.fromEnvironment(base + ("VORELIS_RECONNECT_ATTEMPTS" to bad)) }
        }
        assertThrows<IllegalArgumentException> { BotConfig.fromEnvironment(base + ("VORELIS_RECONNECT_INITIAL_MS" to "0")) }
    }
}
