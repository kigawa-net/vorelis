package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.kigawa.vorelis.persistence.GuildPolicies
import net.kigawa.vorelis.persistence.RecordingPolicySettings
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** In-memory stand-in for the lease table, shared by several "instances". */
private class Cluster {
    val holders = ConcurrentHashMap<ULong, String>()
    val channelOfSession = ConcurrentHashMap<UUID, ULong>()
}

private class FakeLeases(
    private val cluster: Cluster, private val owner: String, override val ttlMillis: Long = 300,
) : LeaseGate {
    override val renewIntervalMillis = 20L
    val events = CopyOnWriteArrayList<String>()
    @Volatile var renewResult: () -> Boolean = { true }

    override fun acquire(sessionId: UUID): Boolean {
        val channel = cluster.channelOfSession.getValue(sessionId)
        val won = cluster.holders.compute(channel) { _, current -> current ?: owner } == owner
        events += "acquire:$won"
        return won
    }

    override fun renew(sessionId: UUID): Boolean = renewResult().also { events += "renew:$it" }

    override fun release(sessionId: UUID) {
        cluster.holders.remove(cluster.channelOfSession.getValue(sessionId), owner)
        events += "release"
    }

    override fun heldElsewhere(channelIds: Collection<ULong>) =
        channelIds.filter { cluster.holders[it]?.let { holder -> holder != owner } == true }.toSet()
}

internal class RecordingLeaseTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val admin = Actor(100u, canManage = true)
    private val cluster = Cluster()
    private val discarded = AtomicInteger()

    @AfterEach
    fun cleanup() = scope.cancel()

    private class Run(val control: RecordingControl, val leases: FakeLeases, val finalized: CompletableDeferred<Unit>)

    private fun instance(owner: String, ttl: Long = 300): Run {
        val leases = FakeLeases(cluster, owner, ttl)
        val finalized = CompletableDeferred<Unit>()
        val control = RecordingControl(
            scope, 55u, ConsentService(FakeConsentStore(setOf(1u))),
            { channel ->
                val id = UUID.randomUUID()
                cluster.channelOfSession[id] = channel
                PreparedRecording(id, channel, discard = { discarded.incrementAndGet() }) { stop ->
                    stop.await()
                    finalized.complete(Unit) // the run's FINALIZE step
                }
            },
            { RecordingStatus.RECORDING }, 5_000, leases,
        )
        return Run(control, leases, finalized)
    }

    @Test
    fun `a second instance is refused the channel the first one records`() = runBlocking<Unit> {
        val a = instance("a")
        val b = instance("b")
        assertInstanceOf(StartResult.Started::class.java, a.control.start(admin, 10u))
        assertEquals(StartResult.LeasedElsewhere, b.control.start(admin, 10u))
        assertEquals(1, discarded.get(), "the refused attempt must not leave a session behind")
        assertEquals(listOf("acquire:false"), b.leases.events.toList())
        // Another channel is free, and so is the first one once its recording stops and releases.
        assertInstanceOf(StartResult.Started::class.java, b.control.start(admin, 11u))
        a.control.stop(admin)
        assertTrue(a.leases.events.contains("release"))
        b.control.stop(admin)
        assertInstanceOf(StartResult.Started::class.java, b.control.start(admin, 10u))
    }

    @Test
    fun `a lost lease stops the recording so it is finalized`() = runBlocking<Unit> {
        val a = instance("a")
        a.control.start(admin, 10u)
        a.leases.renewResult = { false }
        withTimeout(3_000) { a.finalized.await() }
        withTimeout(3_000) { while (a.control.active() != null) delay(10) }
        assertTrue(a.leases.events.contains("release"))
    }

    @Test
    fun `a healthy lease is renewed repeatedly and the recording keeps running`() = runBlocking<Unit> {
        val a = instance("a")
        a.control.start(admin, 10u)
        withTimeout(3_000) { while (a.leases.events.count { it == "renew:true" } < 3) delay(10) }
        assertFalse(a.finalized.isCompleted)
        assertEquals(10uL, a.control.active()?.first)
    }

    @Test
    fun `renew errors are tolerated for less than one lease period only`() = runBlocking<Unit> {
        val a = instance("a", ttl = 400)
        a.control.start(admin, 10u)
        a.leases.renewResult = { throw IllegalStateException("db down") }
        delay(150)
        assertFalse(a.finalized.isCompleted, "a short outage must not stop the recording")
        a.leases.renewResult = { true }
        delay(150)
        assertFalse(a.finalized.isCompleted)
        a.leases.renewResult = { throw IllegalStateException("db down") }
        withTimeout(3_000) { a.finalized.await() }
    }

    @Test
    fun `a failing acquire reports Failed and discards the session`() {
        val leases = object : LeaseGate by LeaseGate.None {
            override fun acquire(sessionId: UUID): Boolean = throw IllegalStateException("db down")
        }
        val control = RecordingControl(
            scope, 55u, ConsentService(FakeConsentStore(emptySet())),
            { PreparedRecording(UUID.randomUUID(), it, discard = { discarded.incrementAndGet() }) { stop -> stop.await() } },
            { null }, 1_000, leases,
        )
        assertEquals(StartResult.Failed, control.start(admin, 10u))
        assertEquals(1, discarded.get())
        assertEquals(null, control.active())
    }

    @Test
    fun `auto-record skips a channel held by another instance and takes the next best`() = runBlocking<Unit> {
        cluster.holders[10u] = "other"
        val target = object : AutoRecordTarget {
            val started = CopyOnWriteArrayList<ULong>()
            override fun state() = RecorderState.IDLE to null
            override fun start(channelId: ULong): Boolean = started.add(channelId)
            override suspend fun stop() = Unit
            override fun unavailable(channelIds: Set<ULong>) = FakeLeases(cluster, "me").heldElsewhere(channelIds)
        }
        val policies = GuildPolicies(RecordingPolicySettings(true, emptySet(), 1, 0, 0, emptySet(), emptySet(), null), emptyMap())
        val driver = AutoRecordDriver(scope, AutoRecordEngine(1u, policies), target, pollMillis = 20)
        // Channel 10 is fuller but leased elsewhere; channel 11 must be chosen.
        driver.snapshot(mapOf(10uL to listOf(5uL, 6uL, 7uL), 11uL to listOf(8uL)))
        withTimeout(3_000) { while (target.started.isEmpty()) delay(10) }
        assertEquals(listOf(11uL), target.started.toList())
        driver.close()
    }

    @Test
    fun `auto-record joins a skipped channel once the other instance lets go`() = runBlocking<Unit> {
        cluster.holders[10u] = "other"
        val target = object : AutoRecordTarget {
            val started = CopyOnWriteArrayList<ULong>()
            override fun state() = RecorderState.IDLE to null
            override fun start(channelId: ULong): Boolean = started.add(channelId)
            override suspend fun stop() = Unit
            override fun unavailable(channelIds: Set<ULong>) = FakeLeases(cluster, "me").heldElsewhere(channelIds)
        }
        val policies = GuildPolicies(RecordingPolicySettings(true, emptySet(), 1, 0, 0, emptySet(), emptySet(), null), emptyMap())
        val driver = AutoRecordDriver(scope, AutoRecordEngine(1u, policies), target, pollMillis = 20)
        driver.snapshot(mapOf(10uL to listOf(5uL)))
        delay(150)
        assertTrue(target.started.isEmpty())
        cluster.holders.remove(10u)
        withTimeout(3_000) { while (target.started.isEmpty()) delay(10) }
        assertEquals(listOf(10uL), target.started.toList())
        driver.close()
    }

    @Test
    fun `the engine never joins an unavailable channel`() {
        val policies = GuildPolicies(RecordingPolicySettings(true, emptySet(), 1, 0, 0, emptySet(), emptySet(), null), emptyMap())
        val engine = AutoRecordEngine(1u, policies)
        engine.enter(10u, 5u); engine.enter(10u, 6u); engine.enter(11u, 7u)
        assertEquals(AutoAction.Join(11u), engine.evaluate(0, RecorderState.IDLE, null, setOf(10uL)).action)
    }
}
