package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import java.util.UUID

/** Object keys and guild of a recording, read before its stored audio is removed from S3. */
data class RecordingDeletionTargets(
    val sessionId: UUID,
    val guildId: UUID,
    val segmentObjectKeys: List<String>,
    val exportObjectKeys: List<String>,
)

data class DeletedRecording(val guildId: UUID, val segments: Int, val exports: Int)

data class ExpiredRecording(val sessionId: UUID, val guildId: UUID)

class RecordingDeletionRepository internal constructor(private val database: Database) {
    /** Returns null when the session does not exist (already deleted). */
    fun findTargets(sessionId: UUID): RecordingDeletionTargets? = transaction(database) {
        val guildId = Sessions.select(Sessions.guildId).where { Sessions.id eq sessionId }
            .singleOrNull()?.get(Sessions.guildId) ?: return@transaction null
        RecordingDeletionTargets(
            sessionId,
            guildId,
            Segments.select(Segments.objectKey).where { Segments.sessionId eq sessionId }
                .map { it[Segments.objectKey] },
            Exports.select(Exports.objectKey).where { Exports.sessionId eq sessionId }
                .map { it[Exports.objectKey] },
        )
    }

    /**
     * Removes the session and every row that hangs off it in one transaction, children first.
     * Returns null when the session is already gone, so repeated deletes are no-ops.
     */
    fun deleteSession(sessionId: UUID): DeletedRecording? = transaction(database) {
        val guildId = Sessions.select(Sessions.guildId).where { Sessions.id eq sessionId }.forUpdate()
            .singleOrNull()?.get(Sessions.guildId) ?: return@transaction null

        val transcriptIds = Transcripts.select(Transcripts.id).where { Transcripts.sessionId eq sessionId }
            .map { it[Transcripts.id] }
        if (transcriptIds.isNotEmpty()) {
            TranscriptSegments.deleteWhere { TranscriptSegments.transcriptId inList transcriptIds }
            Summaries.deleteWhere { Summaries.transcriptId inList transcriptIds }
        }
        Transcripts.deleteWhere { Transcripts.sessionId eq sessionId }
        ChatMessages.deleteWhere { ChatMessages.sessionId eq sessionId }
        val exports = Exports.deleteWhere { Exports.sessionId eq sessionId }
        val segments = Segments.deleteWhere { Segments.sessionId eq sessionId }
        Gaps.deleteWhere { Gaps.sessionId eq sessionId }
        Tracks.deleteWhere { Tracks.sessionId eq sessionId }
        RecordingConsents.deleteWhere { RecordingConsents.sessionId eq sessionId }
        Participants.deleteWhere { Participants.sessionId eq sessionId }
        RecordingLeases.deleteWhere { RecordingLeases.sessionId eq sessionId }
        Sessions.deleteWhere { Sessions.id eq sessionId }
        DeletedRecording(guildId, segments, exports)
    }

    /** Completed sessions that ended before [endedAtBefore], oldest first. */
    fun findExpired(endedAtBefore: Instant, limit: Int): List<ExpiredRecording> {
        require(limit > 0) { "Limit must be positive" }
        return transaction(database) {
            Sessions.select(Sessions.id, Sessions.guildId).where {
                (Sessions.status eq RecordingStatus.COMPLETED) and Sessions.endedAt.isNotNull() and
                    (Sessions.endedAt less endedAtBefore.toUtcDateTime())
            }.orderBy(Sessions.endedAt to SortOrder.ASC, Sessions.id to SortOrder.ASC)
                .limit(limit)
                .map { ExpiredRecording(it[Sessions.id], it[Sessions.guildId]) }
        }
    }
}
