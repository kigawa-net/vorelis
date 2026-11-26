package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import java.util.UUID

data class RecordingExport(
    val id: UUID,
    val sessionId: UUID,
    val trackId: UUID?,
    val format: String,
    val objectKey: String,
    val bytes: Long,
    val createdAt: Instant,
)

class ExportRepository internal constructor(private val database: Database) {
    /** The first registration of an object key in a session retains its metadata. */
    fun register(sessionId: UUID, format: String, objectKey: String, bytes: Long): RecordingExport =
        transaction(database) {
            // Serialize registrations even when different callers specify different formats for the same key.
            requireNotNull(Sessions.select(Sessions.id).where { Sessions.id eq sessionId }.forUpdate().singleOrNull()) {
                "Recording session does not exist"
            }
            Exports.selectAll().where { (Exports.sessionId eq sessionId) and (Exports.objectKey eq objectKey) }
                .orderBy(Exports.createdAt to SortOrder.ASC, Exports.id to SortOrder.ASC)
                .limit(1).singleOrNull()?.let { return@transaction it.toExport() }

            val exportId = UUID.randomUUID()
            Exports.insert {
                it[id] = exportId
                it[Exports.sessionId] = sessionId
                it[trackId] = null
                it[Exports.format] = format
                it[Exports.objectKey] = objectKey
                it[Exports.bytes] = bytes
            }
            Exports.selectAll().where { Exports.id eq exportId }.single().toExport()
        }

    fun listBySession(sessionId: UUID): List<RecordingExport> = transaction(database) {
        Exports.selectAll().where { Exports.sessionId eq sessionId }
            .orderBy(Exports.createdAt to SortOrder.ASC, Exports.id to SortOrder.ASC)
            .map { it.toExport() }
    }

    fun findBySession(sessionId: UUID, exportId: UUID): RecordingExport? = transaction(database) {
        Exports.selectAll().where { (Exports.sessionId eq sessionId) and (Exports.id eq exportId) }
            .singleOrNull()?.toExport()
    }

    private fun ResultRow.toExport() = RecordingExport(
        this[Exports.id], this[Exports.sessionId], this[Exports.trackId], this[Exports.format],
        this[Exports.objectKey], this[Exports.bytes], this[Exports.createdAt].toUtcInstant(),
    )
}
