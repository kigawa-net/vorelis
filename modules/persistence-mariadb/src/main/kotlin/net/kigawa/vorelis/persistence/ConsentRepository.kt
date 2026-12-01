package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.util.UUID

data class UserConsent(val guildId: UUID, val userId: ULong, val granted: Boolean, val updatedAt: Instant)

/** Standing consent per guild and user. A user without a row has not consented. */
class ConsentRepository internal constructor(private val database: Database) {
    fun grant(guildId: UUID, userId: ULong) = upsert(guildId, userId, true)

    fun revoke(guildId: UUID, userId: ULong) = upsert(guildId, userId, false)

    fun upsert(guildId: UUID, userId: ULong, granted: Boolean): Unit = transaction(database) {
        val now = Instant.now().toUtcDateTime()
        UserConsents.upsert {
            it[UserConsents.guildId] = guildId
            it[UserConsents.userId] = userId
            it[UserConsents.granted] = granted
            it[updatedAt] = now
        }
        Unit
    }

    fun isGranted(guildId: UUID, userId: ULong): Boolean = transaction(database) {
        UserConsents.selectAll().where { (UserConsents.guildId eq guildId) and (UserConsents.userId eq userId) }
            .singleOrNull()?.get(UserConsents.granted) ?: false
    }

    fun listGranted(guildId: UUID): Set<ULong> = transaction(database) {
        UserConsents.selectAll().where { (UserConsents.guildId eq guildId) and (UserConsents.granted eq true) }
            .map { it[UserConsents.userId] }.toSet()
    }

    /** Users who explicitly refused (used when consent is granted by default). */
    fun listRevoked(guildId: UUID): Set<ULong> = transaction(database) {
        UserConsents.selectAll().where { (UserConsents.guildId eq guildId) and (UserConsents.granted eq false) }
            .map { it[UserConsents.userId] }.toSet()
    }

    /** Every recorded decision, granted or revoked, ordered by user ID. */
    fun list(guildId: UUID): List<UserConsent> = transaction(database) {
        UserConsents.selectAll().where { UserConsents.guildId eq guildId }
            .orderBy(UserConsents.userId to SortOrder.ASC)
            .map { UserConsent(it[UserConsents.guildId], it[UserConsents.userId], it[UserConsents.granted], it[UserConsents.updatedAt].toUtcInstant()) }
    }
}
