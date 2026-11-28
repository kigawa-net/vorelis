package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.VarCharColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.stringLiteral
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import java.util.UUID

data class AuditLog(
    val id: UUID,
    val guildId: UUID?,
    val actorUserId: ULong?,
    val action: String,
    val details: JsonObject,
    val createdAt: Instant,
)

class AuditLogRepository internal constructor(private val database: Database) {
    /**
     * [details] must stay small ([MAX_DETAILS_CHARS]) and must never carry audio, tokens or cookies;
     * callers choose what goes in. Oversized details are rejected rather than truncated.
     */
    fun record(guildId: UUID?, actorUserId: ULong?, action: String, details: JsonObject): UUID {
        require(action.isNotBlank() && action.length <= MAX_ACTION_CHARS) { "Invalid audit action" }
        val encoded = Json.encodeToString(JsonObject.serializer(), details)
        require(encoded.length <= MAX_DETAILS_CHARS) { "Audit details exceed $MAX_DETAILS_CHARS characters" }
        val logId = UUID.randomUUID()
        transaction(database) {
            AuditLogs.insert {
                it[id] = logId
                it[AuditLogs.guildId] = guildId
                it[AuditLogs.actorUserId] = actorUserId
                it[AuditLogs.action] = action
                it[AuditLogs.details] = encoded
            }
        }
        return logId
    }

    /** Entries whose details name [sessionId] as `recordingId`, newest first. */
    fun listBySession(sessionId: UUID, limit: Int = 100, offset: Long = 0): List<AuditLog> = transaction(database) {
        val recordingId = CustomFunction("JSON_VALUE", VarCharColumnType(64), AuditLogs.details, stringLiteral("$.recordingId"))
        AuditLogs.selectAll().where { recordingId eq sessionId.toString() }
            .orderBy(AuditLogs.createdAt to SortOrder.DESC, AuditLogs.id to SortOrder.DESC)
            .limit(limit).offset(offset).map { it.toAuditLog() }
    }

    /**
     * Entries of one guild, newest first. [action] is an exact match, or a prefix match when [actionPrefix] is true.
     * [from] is inclusive and [to] exclusive. Paging is done in SQL.
     */
    fun search(
        guildId: UUID,
        limit: Int,
        offset: Long,
        action: String? = null,
        actionPrefix: Boolean = false,
        from: Instant? = null,
        to: Instant? = null,
    ): List<AuditLog> = transaction(database) {
        var condition: Op<Boolean> = AuditLogs.guildId eq guildId
        if (action != null) {
            condition = condition and if (actionPrefix) {
                CustomFunction("LEFT", VarCharColumnType(MAX_ACTION_CHARS), AuditLogs.action, intLiteral(action.length)) eq action
            } else {
                AuditLogs.action eq action
            }
        }
        if (from != null) condition = condition and (AuditLogs.createdAt greaterEq from.toUtcDateTime())
        if (to != null) condition = condition and (AuditLogs.createdAt less to.toUtcDateTime())
        AuditLogs.selectAll().where { condition }
            .orderBy(AuditLogs.createdAt to SortOrder.DESC, AuditLogs.id to SortOrder.DESC)
            .limit(limit).offset(offset).map { it.toAuditLog() }
    }

    private fun ResultRow.toAuditLog() = AuditLog(
        this[AuditLogs.id], this[AuditLogs.guildId], this[AuditLogs.actorUserId], this[AuditLogs.action],
        Json.decodeFromString(JsonObject.serializer(), this[AuditLogs.details]), this[AuditLogs.createdAt].toUtcInstant(),
    )

    companion object {
        const val MAX_ACTION_CHARS = 64
        const val MAX_DETAILS_CHARS = 2048
    }
}
