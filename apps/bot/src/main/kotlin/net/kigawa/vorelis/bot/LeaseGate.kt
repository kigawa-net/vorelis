package net.kigawa.vorelis.bot

import net.kigawa.vorelis.persistence.MariaDbPersistence
import java.time.Duration
import java.util.UUID

/** Per-channel recording leases as the bot needs them; [PersistenceLeaseGate] is the database-backed one. */
internal interface LeaseGate {
    val ttlMillis: Long
    val renewIntervalMillis: Long get() = ttlMillis / 3

    /** Takes the lease of the session's channel. False when another instance holds it. */
    fun acquire(sessionId: UUID): Boolean
    fun renew(sessionId: UUID): Boolean
    fun release(sessionId: UUID)

    /** Which of [channelIds] (Discord IDs) are leased by another instance right now. */
    fun heldElsewhere(channelIds: Collection<ULong>): Set<ULong>

    /** No coordination: every acquire succeeds (single-instance setups and tests). */
    object None : LeaseGate {
        override val ttlMillis = 30_000L
        override fun acquire(sessionId: UUID) = true
        override fun renew(sessionId: UUID) = true
        override fun release(sessionId: UUID) = Unit
        override fun heldElsewhere(channelIds: Collection<ULong>): Set<ULong> = emptySet()
    }
}

internal class PersistenceLeaseGate(
    private val persistence: MariaDbPersistence,
    private val owner: String,
    private val ttl: Duration,
) : LeaseGate {
    override val ttlMillis: Long get() = ttl.toMillis()

    override fun acquire(sessionId: UUID): Boolean {
        val session = checkNotNull(persistence.sessions.find(sessionId)) { "Session is missing" }
        return persistence.leases.acquire(session.guildId, session.channelId, sessionId, owner, ttl)
    }

    override fun renew(sessionId: UUID) = persistence.leases.renew(sessionId, owner, ttl)

    override fun release(sessionId: UUID) {
        persistence.leases.release(sessionId, owner)
    }

    override fun heldElsewhere(channelIds: Collection<ULong>): Set<ULong> {
        val known = channelIds.mapNotNull { persistence.channels.findByDiscordId(it) }
        if (known.isEmpty()) return emptySet()
        val held = persistence.leases.heldByOthers(known.map { it.id }, owner)
        return known.filter { it.id in held }.map { it.discordId }.toSet()
    }
}

/** Instance ID for lease ownership: VORELIS_INSTANCE_ID, or host name + PID + random suffix. */
internal fun defaultInstanceId(): String {
    val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrDefault("bot")
    return "$host-${ProcessHandle.current().pid()}-${UUID.randomUUID().toString().take(8)}"
}
