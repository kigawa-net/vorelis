package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.ByteBuffer
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Who holds the recording lease of a channel, and until when (database clock, UTC). */
data class LeaseHolder(val owner: String, val sessionId: UUID, val leaseUntil: Instant)

/**
 * Per-channel recording leases: at most one bot process records a channel. All timing uses the database clock, so
 * processes with skewed clocks agree. A lease is taken when the channel has no lease, the existing one expired, or the
 * caller already owns it.
 */
class LeaseRepository internal constructor(private val database: Database) {
    /** Atomically takes or refreshes the lease of [channelId] for [sessionId]. False when another owner holds a live lease. */
    fun acquire(guildId: UUID, channelId: UUID, sessionId: UUID, owner: String, ttl: Duration): Boolean {
        val micros = ttlMicros(ttl)
        return transaction(database) {
            val connection = connection.connection as Connection
            // Assignment order matters: owner is decided first, so the later columns follow whoever owns the row now.
            connection.prepareStatement(
                """
                INSERT INTO recording_leases (id, guild_id, channel_id, session_id, owner, lease_until)
                VALUES (?, ?, ?, ?, ?, TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(3)))
                ON DUPLICATE KEY UPDATE
                    owner = IF(owner = VALUES(owner) OR lease_until < UTC_TIMESTAMP(3), VALUES(owner), owner),
                    session_id = IF(owner = VALUES(owner), VALUES(session_id), session_id),
                    guild_id = IF(owner = VALUES(owner), VALUES(guild_id), guild_id),
                    lease_until = IF(owner = VALUES(owner), VALUES(lease_until), lease_until)
                """.trimIndent(),
            ).use {
                it.setBytes(1, bytes(UUID.randomUUID()))
                it.setBytes(2, bytes(guildId))
                it.setBytes(3, bytes(channelId))
                it.setBytes(4, bytes(sessionId))
                it.setString(5, owner)
                it.setLong(6, micros)
                it.executeUpdate()
            }
            connection.prepareStatement("SELECT owner, session_id FROM recording_leases WHERE channel_id = ?").use {
                it.setBytes(1, bytes(channelId))
                it.executeQuery().use { rs -> rs.next() && rs.getString(1) == owner && uuid(rs.getBytes(2)) == sessionId }
            }
        }
    }

    /** Extends a lease that [owner] still holds and that has not expired. */
    fun renew(sessionId: UUID, owner: String, ttl: Duration): Boolean {
        val micros = ttlMicros(ttl)
        return transaction(database) {
            (connection.connection as Connection).prepareStatement(
                """
                UPDATE recording_leases SET lease_until = TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(3))
                WHERE session_id = ? AND owner = ? AND lease_until >= UTC_TIMESTAMP(3)
                """.trimIndent(),
            ).use {
                it.setLong(1, micros)
                it.setBytes(2, bytes(sessionId))
                it.setString(3, owner)
                it.executeUpdate() == 1
            }
        }
    }

    /** Drops the lease of [sessionId] if [owner] holds it. */
    fun release(sessionId: UUID, owner: String): Boolean = transaction(database) {
        (connection.connection as Connection).prepareStatement(
            "DELETE FROM recording_leases WHERE session_id = ? AND owner = ?",
        ).use {
            it.setBytes(1, bytes(sessionId))
            it.setString(2, owner)
            it.executeUpdate() == 1
        }
    }

    /** The current row for [channelId], expired or not; null when none. */
    fun holder(channelId: UUID): LeaseHolder? = transaction(database) {
        (connection.connection as Connection).prepareStatement(
            """
            SELECT owner, session_id, TIMESTAMPDIFF(MICROSECOND, '1970-01-01 00:00:00', lease_until)
            FROM recording_leases WHERE channel_id = ?
            """.trimIndent(),
        ).use {
            it.setBytes(1, bytes(channelId))
            it.executeQuery().use { rs ->
                if (!rs.next()) null
                else {
                    val micros = rs.getLong(3)
                    LeaseHolder(
                        rs.getString(1), uuid(rs.getBytes(2)),
                        Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000),
                    )
                }
            }
        }
    }

    /** Channels among [channelIds] with an unexpired lease held by someone other than [owner]. */
    fun heldByOthers(channelIds: Collection<UUID>, owner: String): Set<UUID> {
        if (channelIds.isEmpty()) return emptySet()
        return transaction(database) {
            val marks = channelIds.joinToString(",") { "?" }
            (connection.connection as Connection).prepareStatement(
                "SELECT channel_id FROM recording_leases WHERE owner <> ? AND lease_until >= UTC_TIMESTAMP(3) AND channel_id IN ($marks)",
            ).use { st ->
                st.setString(1, owner)
                channelIds.forEachIndexed { i, id -> st.setBytes(i + 2, bytes(id)) }
                st.executeQuery().use { rs -> buildSet { while (rs.next()) add(uuid(rs.getBytes(1))) } }
            }
        }
    }

    private fun ttlMicros(ttl: Duration): Long {
        val micros = Math.multiplyExact(ttl.toMillis(), 1000L)
        require(micros > 0) { "Lease ttl must be at least one millisecond" }
        return micros
    }

    private fun bytes(id: UUID): ByteArray =
        ByteBuffer.allocate(16).putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()

    private fun uuid(bytes: ByteArray): UUID = ByteBuffer.wrap(bytes).let { UUID(it.long, it.long) }
}
