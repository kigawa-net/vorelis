package net.kigawa.vorelis.bot

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class RecordingControlTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val consent = ConsentService(FakeConsentStore(setOf(1u)))
    private val statuses = ConcurrentHashMap<UUID, RecordingStatus>()
    private val prepared = AtomicInteger()
    private val admin = Actor(100u, canManage = true)
    private val member = Actor(200u, canManage = false)
    private var failRun: Exception? = null
    private val ran = CompletableDeferred<Unit>()

    private fun control(stopTimeout: Long = 5_000, prepare: (ULong) -> PreparedRecording = ::fake) =
        RecordingControl(scope, 55u, consent, prepare, { statuses[it] }, stopTimeout)

    private fun fake(channel: ULong): PreparedRecording {
        prepared.incrementAndGet()
        val id = UUID.randomUUID()
        statuses[id] = RecordingStatus.IDLE
        return PreparedRecording(id, channel) { stop ->
            statuses[id] = RecordingStatus.CONNECTING
            statuses[id] = RecordingStatus.RECORDING
            ran.complete(Unit)
            failRun?.let { throw it }
            stop.await()
            statuses[id] = RecordingStatus.FINALIZING
        }
    }

    @AfterEach
    fun cleanup() = scope.cancel()

    @Test
    fun `start uses the default channel then a second start only reports state`() = runBlocking<Unit> {
        val control = control()
        val first = assertInstanceOf(StartResult.Started::class.java, control.start(admin))
        assertEquals(55uL, first.channelId)
        ran.await()
        val second = assertInstanceOf(StartResult.AlreadyRecording::class.java, control.start(admin, 99u))
        assertEquals(first.sessionId, second.sessionId)
        assertEquals(RecordingStatus.RECORDING, second.status)
        assertEquals(1, prepared.get())
    }

    @Test
    fun `start uses the member's current channel when no option and no default`() = runBlocking<Unit> {
        val control = RecordingControl(scope, null, consent, ::fake, { statuses[it] }, 5_000)
        val started = assertInstanceOf(StartResult.Started::class.java, control.start(admin, memberChannelId = 77u))
        assertEquals(77uL, started.channelId)
    }

    @Test
    fun `a member in a voice channel may start recording`() = runBlocking<Unit> {
        val control = RecordingControl(scope, null, consent, ::fake, { statuses[it] }, 5_000)
        val started = assertInstanceOf(StartResult.Started::class.java, control.start(member, memberChannelId = 88u))
        assertEquals(88uL, started.channelId)
        // 停止も開始と同じ基準（VC 在室なら可）
        assertInstanceOf(StopResult.Stopped::class.java, control.stop(member, memberChannelId = 88u))
    }

    @Test
    fun `a member cannot target another channel explicitly`() {
        val control = RecordingControl(scope, null, consent, ::fake, { statuses[it] }, 5_000)
        assertEquals(StartResult.Denied, control.start(member, channelId = 99u, memberChannelId = 88u))
    }

    @Test
    fun `a member who is not in a voice channel is denied`() {
        val control = RecordingControl(scope, null, consent, ::fake, { statuses[it] }, 5_000)
        assertEquals(StartResult.Denied, control.start(member))
    }

    @Test
    fun `start without any channel is rejected`() {
        val control = RecordingControl(scope, null, consent, ::fake, { statuses[it] }, 5_000)
        assertEquals(StartResult.NoChannel, control.start(admin))
        assertEquals(0, prepared.get())
    }

    @Test
    fun `an explicit channel overrides the default`() {
        val started = assertInstanceOf(StartResult.Started::class.java, control().start(admin, 77u))
        assertEquals(77uL, started.channelId)
    }

    @Test
    fun `stop finalizes the session and allows the next start`() = runBlocking<Unit> {
        val control = control()
        val started = assertInstanceOf(StartResult.Started::class.java, control.start(admin))
        ran.await()
        val stopped = assertInstanceOf(StopResult.Stopped::class.java, control.stop(admin))
        assertEquals(started.sessionId, stopped.sessionId)
        assertTrue(stopped.finished)
        assertEquals(RecordingStatus.FINALIZING, statuses[started.sessionId])
        assertEquals(StopResult.NotRecording, control.stop(admin))
        assertInstanceOf(StatusResult.Idle::class.java, control.status(admin))
        assertInstanceOf(StartResult.Started::class.java, control.start(admin))
        assertEquals(2, prepared.get())
    }

    @Test
    fun `stop without a recording is rejected`() = runBlocking<Unit> {
        assertEquals(StopResult.NotRecording, control().stop(admin))
    }

    @Test
    fun `stop reports an unfinished wind-down after the timeout`() = runBlocking<Unit> {
        val control = control(stopTimeout = 50) { channel ->
            PreparedRecording(UUID.randomUUID(), channel) { CompletableDeferred<Unit>().await() }
        }
        control.start(admin)
        assertFalse((control.stop(admin) as StopResult.Stopped).finished)
    }

    @Test
    fun `requestStop returns immediately while a slow wind-down continues`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val slow = RecordingControl(
            scope, 55u, consent,
            { channel -> PreparedRecording(UUID.randomUUID(), channel) { gate.await() } },
            { RecordingStatus.RECORDING }, 30_000,
        )
        slow.start(admin)
        val stopped = withTimeout(1_000) { slow.requestStop(admin) }
        assertFalse((stopped as StopResult.Stopped).finished)
        gate.complete(Unit)
    }

    @Test
    fun `users without manage permission are denied everything`() = runBlocking<Unit> {
        val control = control()
        assertEquals(StartResult.Denied, control.start(member))
        assertEquals(0, prepared.get())
        control.start(admin)
        assertEquals(StopResult.Denied, control.stop(member))
        assertEquals(StatusResult.Denied, control.status(member))
        assertInstanceOf(StatusResult.Active::class.java, control.status(admin))
    }

    @Test
    fun `a failing run frees the slot and does not leak exceptions`() = runBlocking<Unit> {
        failRun = IllegalStateException("boom")
        val control = control()
        control.start(admin)
        ran.await()
        repeat(100) { if (control.status(admin) is StatusResult.Active) Thread.sleep(10) }
        assertInstanceOf(StatusResult.Idle::class.java, control.status(admin))
    }

    @Test
    fun `an invalid channel and a prepare failure are reported without starting`() {
        val invalid = control { throw InvalidChannelException("no") }
        assertEquals(StartResult.InvalidChannel, invalid.start(admin))
        val broken = control { error("db") }
        assertEquals(StartResult.Failed, broken.start(admin))
        assertInstanceOf(StatusResult.Idle::class.java, broken.status(admin))
    }

    @Test
    fun `start reloads consent and status shows the consented count`() {
        val store = FakeConsentStore(setOf(1u))
        val service = ConsentService(store)
        store.granted.add(2u)
        val control = RecordingControl(scope, 55u, service, ::fake, { statuses[it] })
        control.start(admin)
        assertTrue(service.isAllowed(2u))
        assertEquals(2, (control.status(admin) as StatusResult.Active).consentedUsers)
    }

    @Test
    fun `shutdown stops a running recording`() = runBlocking<Unit> {
        val control = control()
        val started = assertInstanceOf(StartResult.Started::class.java, control.start(admin))
        ran.await()
        control.shutdown()
        assertEquals(RecordingStatus.FINALIZING, statuses[started.sessionId])
    }

    @Test
    fun `failed lease renewals are reported through the hook`() = runBlocking<Unit> {
        val renewFailed = AtomicInteger()
        val failingGate = object : LeaseGate {
            override val ttlMillis = 60L
            override fun acquire(sessionId: UUID) = true
            override fun renew(sessionId: UUID): Boolean = throw IllegalStateException("db down")
            override fun release(sessionId: UUID) = Unit
            override fun heldElsewhere(channelIds: Collection<ULong>) = emptySet<ULong>()
        }
        val control = RecordingControl(scope, 55u, consent, ::fake, { statuses[it] }, 5_000,
            failingGate) { renewFailed.incrementAndGet() }
        control.start(admin)
        ran.await()
        withTimeout(5_000) {
            while (renewFailed.get() == 0) delay(10)
        }
    }
}
