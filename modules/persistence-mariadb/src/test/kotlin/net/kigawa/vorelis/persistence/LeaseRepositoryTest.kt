package net.kigawa.vorelis.persistence

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LeaseRepositoryTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private val ttl = Duration.ofSeconds(30)
    private var nextDiscordId = 1000uL

    @BeforeAll
    fun startMariaDb() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(
                container.host, container.getMappedPort(3306), container.databaseName, container.username, container.password,
            ),
        )
    }

    @AfterAll
    fun stopMariaDb() {
        if (::persistence.isInitialized) persistence.close()
        container.stop()
    }

    private class Target(val guildId: UUID, val channelId: UUID, val sessionId: UUID)

    private fun target(): Target {
        val guild = persistence.guilds.upsert(1uL, "guild")
        val channel = persistence.channels.upsert(guild.id, nextDiscordId++, "vc")
        return Target(guild.id, channel.id, persistence.sessions.create(guild.id, channel.id).id)
    }

    private fun newSession(t: Target) = persistence.sessions.create(t.guildId, t.channelId).id

    private fun expire(channelId: UUID) {
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
            c.prepareStatement("UPDATE recording_leases SET lease_until = TIMESTAMPADD(SECOND, -5, UTC_TIMESTAMP(3)) WHERE channel_id = ?").use {
                it.setBytes(1, java.nio.ByteBuffer.allocate(16).putLong(channelId.mostSignificantBits).putLong(channelId.leastSignificantBits).array())
                assertEquals(1, it.executeUpdate())
            }
        }
    }

    @Test
    fun `acquire records the holder with a future expiry`() {
        val t = target()
        assertNull(persistence.leases.holder(t.channelId))
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, t.sessionId, "a", ttl))
        val holder = checkNotNull(persistence.leases.holder(t.channelId))
        assertEquals("a", holder.owner)
        assertEquals(t.sessionId, holder.sessionId)
        assertTrue(holder.leaseUntil.isAfter(Instant.now().plusSeconds(20)))
    }

    @Test
    fun `concurrent acquires of one channel let exactly one owner win`() {
        val t = target()
        val sessions = List(8) { newSession(t) }
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val wins = AtomicInteger()
        val futures = sessions.mapIndexed { i, session ->
            pool.submit {
                start.await()
                if (persistence.leases.acquire(t.guildId, t.channelId, session, "owner-$i", ttl)) wins.incrementAndGet()
            }
        }
        start.countDown()
        futures.forEach { it.get() }
        pool.shutdown()
        assertEquals(1, wins.get())
        val holder = checkNotNull(persistence.leases.holder(t.channelId))
        assertEquals(sessions[holder.owner.removePrefix("owner-").toInt()], holder.sessionId)
    }

    @Test
    fun `another owner cannot take a live lease but the same owner can refresh it`() {
        val t = target()
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, t.sessionId, "a", ttl))
        assertFalse(persistence.leases.acquire(t.guildId, t.channelId, newSession(t), "b", ttl))
        assertEquals("a", persistence.leases.holder(t.channelId)?.owner)
        val again = newSession(t)
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, again, "a", ttl))
        assertEquals(again, persistence.leases.holder(t.channelId)?.sessionId)
    }

    @Test
    fun `an expired lease is taken over and the old owner can no longer renew`() {
        val t = target()
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, t.sessionId, "a", ttl))
        expire(t.channelId)
        assertFalse(persistence.leases.renew(t.sessionId, "a", ttl), "an expired lease must not be renewed")
        val second = newSession(t)
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, second, "b", ttl))
        val holder = checkNotNull(persistence.leases.holder(t.channelId))
        assertEquals("b", holder.owner)
        assertEquals(second, holder.sessionId)
        assertFalse(persistence.leases.renew(t.sessionId, "a", ttl))
        assertFalse(persistence.leases.release(t.sessionId, "a"))
        assertEquals("b", persistence.leases.holder(t.channelId)?.owner)
    }

    @Test
    fun `renew needs the right owner and extends the expiry`() {
        val t = target()
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, t.sessionId, "a", Duration.ofSeconds(10)))
        val before = checkNotNull(persistence.leases.holder(t.channelId)).leaseUntil
        assertFalse(persistence.leases.renew(t.sessionId, "b", ttl))
        assertTrue(persistence.leases.renew(t.sessionId, "a", Duration.ofSeconds(60)))
        assertTrue(checkNotNull(persistence.leases.holder(t.channelId)).leaseUntil.isAfter(before.plusSeconds(30)))
        assertFalse(persistence.leases.renew(UUID.randomUUID(), "a", ttl))
    }

    @Test
    fun `release frees the channel for another owner`() {
        val t = target()
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, t.sessionId, "a", ttl))
        assertFalse(persistence.leases.release(t.sessionId, "b"))
        assertTrue(persistence.leases.release(t.sessionId, "a"))
        assertNull(persistence.leases.holder(t.channelId))
        assertFalse(persistence.leases.release(t.sessionId, "a"))
        assertTrue(persistence.leases.acquire(t.guildId, t.channelId, newSession(t), "b", ttl))
    }

    @Test
    fun `different channels of one guild are leased independently`() {
        val one = target()
        val two = target()
        assertTrue(persistence.leases.acquire(one.guildId, one.channelId, one.sessionId, "a", ttl))
        assertTrue(persistence.leases.acquire(two.guildId, two.channelId, two.sessionId, "b", ttl))
        assertEquals(setOf(one.channelId), persistence.leases.heldByOthers(listOf(one.channelId, two.channelId), "b"))
        assertEquals(setOf(two.channelId), persistence.leases.heldByOthers(listOf(one.channelId, two.channelId), "a"))
        expire(one.channelId)
        assertEquals(emptySet<UUID>(), persistence.leases.heldByOthers(listOf(one.channelId), "b"))
        assertEquals(emptySet<UUID>(), persistence.leases.heldByOthers(emptyList(), "b"))
    }
}
