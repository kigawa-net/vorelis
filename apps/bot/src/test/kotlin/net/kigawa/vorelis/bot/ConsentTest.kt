package net.kigawa.vorelis.bot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.UUID

internal class FakeConsentStore(initial: Set<ULong> = emptySet()) : ConsentStore {
    val granted = initial.toMutableSet()
    val revoked = mutableSetOf<ULong>()
    override fun setGranted(userId: ULong, granted: Boolean) {
        if (granted) {
            this.granted.add(userId)
            revoked.remove(userId)
        } else {
            this.granted.remove(userId)
            revoked.add(userId)
        }
    }

    override fun listGranted(): Set<ULong> = granted.toSet()
    override fun listRevoked(): Set<ULong> = revoked.toSet()
}

class ConsentServiceTest {
    @Test
    fun `opt-out mode allows everyone except those who refused`() {
        val store = FakeConsentStore()
        val consent = ConsentService(store, defaultGranted = true)
        assertTrue(consent.isAllowed(1uL))
        assertEquals(true, consent.revoke(2uL))
        assertFalse(consent.isAllowed(2uL))
        assertEquals(1, consent.revokedCount)
        assertEquals(true, consent.grant(2uL))
        assertTrue(consent.isAllowed(2uL))
        assertEquals(0, consent.revokedCount)
    }

    @Test
    fun `opt-out mode keeps refusals across reload`() {
        val store = FakeConsentStore()
        val consent = ConsentService(store, defaultGranted = true)
        consent.revoke(3uL)
        consent.reload()
        assertFalse(consent.isAllowed(3uL))
    }

    @Test
    fun `grant and revoke apply immediately and are persisted and audited`() {
        val store = FakeConsentStore()
        val audits = mutableListOf<Pair<String, ULong>>()
        val service = ConsentService(store) { action, user -> audits.add(action to user) }

        assertFalse(service.isAllowed(7u))
        assertTrue(service.grant(7u))
        assertFalse(service.grant(7u))
        assertTrue(service.isAllowed(7u))
        assertEquals(setOf(7uL), store.granted)

        assertTrue(service.revoke(7u))
        assertFalse(service.revoke(7u))
        assertFalse(service.isAllowed(7u))
        assertTrue(store.granted.isEmpty())
        assertEquals(
            listOf("consent.grant" to 7uL, "consent.grant" to 7uL, "consent.revoke" to 7uL, "consent.revoke" to 7uL),
            audits,
        )
    }

    @Test
    fun `existing consent loads at construction and reload follows the store`() {
        val store = FakeConsentStore(setOf(1u, 2u))
        val service = ConsentService(store)
        assertTrue(service.isAllowed(1u))
        store.granted.remove(1u)
        store.granted.add(3u)
        service.reload()
        assertEquals(listOf(false, true, true), listOf(1uL, 2uL, 3uL).map(service::isAllowed))
        assertEquals(2, service.grantedCount)
    }

    @Test
    fun `an audit failure does not undo the decision`() {
        val store = FakeConsentStore(setOf(5u))
        val service = ConsentService(store) { _, _ -> error("audit down") }
        service.revoke(5u)
        assertFalse(service.isAllowed(5u))
        assertTrue(store.granted.isEmpty())
    }

    @Test
    fun `a store failure leaves memory unchanged`() {
        val failing = object : ConsentStore {
            override fun setGranted(userId: ULong, granted: Boolean) = error("db down")
            override fun listGranted(): Set<ULong> = emptySet()
        }
        val service = ConsentService(failing)
        assertThrows<IllegalStateException> { service.grant(1u) }
        assertFalse(service.isAllowed(1u))
    }
}

class ConsentFilterTest {
    private val published = mutableListOf<RecordedSegment>()
    private val store = FakeConsentStore()
    private val consent = ConsentService(store)
    private val recorder = SegmentRecorder(1u, 2u, UUID.randomUUID(), 60_000, consent) { published.add(it) }

    @Test
    fun `only consented users are stored and the rest are counted`() {
        consent.grant(3u)
        recorder.append(packet(0, userId = 3))
        recorder.append(packet(20, userId = 4))
        recorder.append(packet(40, userId = 4))
        recorder.append(packet(60, userId = 5))
        recorder.flush()

        assertEquals(listOf(3u), published.map { it.key.userId.toUInt() })
        assertEquals(3L, recorder.unconsentedPackets)
        assertEquals(2, recorder.unconsentedUsers)
    }

    @Test
    fun `nothing is stored when nobody consented`() {
        repeat(10) { recorder.append(packet(it * 20L, userId = 3)) }
        recorder.flush()
        assertTrue(published.isEmpty())
        assertEquals(10L, recorder.unconsentedPackets)
        assertEquals(1, recorder.unconsentedUsers)
    }

    @Test
    fun `revoke stops storing and drops audio still buffered`() {
        consent.grant(3u)
        recorder.append(packet(0, userId = 3))
        recorder.append(packet(20, userId = 3))
        consent.revoke(3u)
        recorder.append(packet(40, userId = 3))
        recorder.flush()

        assertTrue(published.isEmpty())
        assertEquals(1L, recorder.unconsentedPackets)
    }

    @Test
    fun `revoke keeps segments already flushed and other users unaffected`() {
        val short = SegmentRecorder(1u, 2u, UUID.randomUUID(), 1_000, consent) { published.add(it) }
        consent.grant(3u)
        consent.grant(4u)
        short.append(packet(0, userId = 3))
        short.append(packet(20, userId = 4))
        short.append(packet(1_000, userId = 3)) // rotates user 3's first segment
        consent.revoke(3u)
        short.append(packet(1_020, userId = 3))
        short.append(packet(1_040, userId = 4))
        short.flush()

        val user3 = published.filter { it.key.userId.toLong() == 3L }
        assertEquals(listOf(1L), user3.map { it.packetCount })
        assertEquals(0L, user3.single().startMillis)
        assertEquals(2L, published.filter { it.key.userId.toLong() == 4L }.sumOf { it.packetCount })
    }

    @Test
    fun `a participant joining mid-session without consent is dropped and one who consents later is stored from then on`() {
        consent.grant(3u)
        recorder.append(packet(0, userId = 3))
        recorder.append(packet(100, userId = 9)) // joined late, no consent
        recorder.append(packet(120, userId = 9))
        consent.grant(9u)
        recorder.append(packet(140, userId = 9))
        recorder.flush()

        val late = published.single { it.key.userId.toLong() == 9L }
        assertEquals(1L, late.packetCount)
        assertEquals(140L, late.startMillis)
        assertEquals(2L, recorder.unconsentedPackets)
    }
}
