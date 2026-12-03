package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.Connection
import java.time.Instant
import java.util.UUID

data class Transcript(
    val id: UUID,
    val sessionId: UUID,
    val language: String?,
    val model: String?,
    val text: String?,
    val durationSeconds: Double?,
    val createdAt: Instant,
    val segments: List<TranscriptSegment>,
)

/** [userId] is the speaker for per-track transcription; null for segments of the mixed audio. */
data class TranscriptSegment(val startMillis: Long, val endMillis: Long, val text: String, val userId: ULong? = null)

class TranscriptRepository internal constructor(private val database: Database) {
    /** Creates or updates the transcript header and returns its stable ID. */
    fun create(sessionId: UUID, language: String?, model: String): UUID =
        upsertTranscript(sessionId, language, model, null, null)

    /** Replaces both the transcript metadata and all segments in a single transaction. */
    fun save(
        sessionId: UUID,
        language: String?,
        model: String,
        text: String,
        durationSeconds: Double?,
        segments: List<TranscriptSegment>,
    ): UUID = transaction(database) {
        val id = upsertTranscript(sessionId, language, model, text, durationSeconds)
        replaceSegments(id, segments)
        id
    }

    fun replaceSegments(transcriptId: UUID, segments: List<TranscriptSegment>): Unit = transaction(database) {
        requireNotNull(Transcripts.select(Transcripts.id).where { Transcripts.id eq transcriptId }.forUpdate().singleOrNull()) {
            "Transcript does not exist"
        }
        TranscriptSegments.deleteWhere { TranscriptSegments.transcriptId eq transcriptId }
        TranscriptSegments.batchInsert(segments, shouldReturnGeneratedValues = false) { segment ->
            this[TranscriptSegments.id] = UUID.randomUUID()
            this[TranscriptSegments.transcriptId] = transcriptId
            this[TranscriptSegments.userId] = segment.userId
            this[TranscriptSegments.startMillis] = segment.startMillis
            this[TranscriptSegments.endMillis] = segment.endMillis
            this[TranscriptSegments.segmentText] = segment.text
        }
        Unit
    }

    /** Same as [create]: returns the stable transcript ID, creating the header on first use. */
    fun ensure(sessionId: UUID, language: String?, model: String): UUID =
        upsertTranscript(sessionId, language, model, null, null)

    /**
     * Replaces only [userId]'s segments (null = the mixed-audio segments) and leaves other speakers' rows intact.
     * A non-null [userId] is also recorded as transcribed, even when it has no segments.
     */
    fun replaceSegments(transcriptId: UUID, userId: ULong?, segments: List<TranscriptSegment>): Unit =
        transaction(database) {
            requireNotNull(Transcripts.select(Transcripts.id).where { Transcripts.id eq transcriptId }.forUpdate().singleOrNull()) {
                "Transcript does not exist"
            }
            TranscriptSegments.deleteWhere {
                (TranscriptSegments.transcriptId eq transcriptId) and
                    (if (userId == null) TranscriptSegments.userId.isNull() else TranscriptSegments.userId eq userId)
            }
            TranscriptSegments.batchInsert(segments, shouldReturnGeneratedValues = false) { segment ->
                this[TranscriptSegments.id] = UUID.randomUUID()
                this[TranscriptSegments.transcriptId] = transcriptId
                this[TranscriptSegments.userId] = userId
                this[TranscriptSegments.startMillis] = segment.startMillis
                this[TranscriptSegments.endMillis] = segment.endMillis
                this[TranscriptSegments.segmentText] = segment.text
            }
            if (userId != null) {
                TranscriptTracks.insertIgnore {
                    it[TranscriptTracks.transcriptId] = transcriptId
                    it[TranscriptTracks.userId] = userId
                }
            }
        }

    /** Number of segments stored for [userId] (null = mixed audio). */
    fun listByUser(transcriptId: UUID, userId: ULong?): Long = transaction(database) {
        TranscriptSegments.selectAll().where {
            (TranscriptSegments.transcriptId eq transcriptId) and
                (if (userId == null) TranscriptSegments.userId.isNull() else TranscriptSegments.userId eq userId)
        }.count()
    }

    /** Number of speakers whose track has finished transcription (including silent ones). */
    fun completedTrackCount(transcriptId: UUID): Long = transaction(database) {
        TranscriptTracks.selectAll().where { TranscriptTracks.transcriptId eq transcriptId }.count()
    }

    /**
     * Replaces rows of [userId] inside [windowStart, windowEnd] only (a single uploaded segment).
     * Retried live jobs for the same segment converge; other windows and speakers are untouched.
     */
    fun replaceWindow(
        transcriptId: UUID,
        userId: ULong,
        windowStart: Long,
        windowEnd: Long,
        segments: List<TranscriptSegment>,
    ): Unit = transaction(database) {
        require(windowStart >= 0 && windowEnd >= windowStart) { "Invalid live transcript window" }
        requireNotNull(Transcripts.select(Transcripts.id).where { Transcripts.id eq transcriptId }.forUpdate().singleOrNull()) {
            "Transcript does not exist"
        }
        TranscriptSegments.deleteWhere {
            (TranscriptSegments.transcriptId eq transcriptId) and
                (TranscriptSegments.userId eq userId) and
                (TranscriptSegments.startMillis greaterEq windowStart) and
                (TranscriptSegments.endMillis lessEq windowEnd)
        }
        TranscriptSegments.batchInsert(segments, shouldReturnGeneratedValues = false) { segment ->
            this[TranscriptSegments.id] = UUID.randomUUID()
            this[TranscriptSegments.transcriptId] = transcriptId
            this[TranscriptSegments.userId] = segment.userId ?: userId
            this[TranscriptSegments.startMillis] = segment.startMillis
            this[TranscriptSegments.endMillis] = segment.endMillis
            this[TranscriptSegments.segmentText] = segment.text
        }
        Unit
    }

    /**
     * Rebuilds the full text (time-ordered segments joined by newlines) and the duration from all segments.
     * Returns the rebuilt text so callers can skip work that would only see an empty transcript.
     */
    fun rebuildText(transcriptId: UUID): String = transaction(database) {
        requireNotNull(Transcripts.select(Transcripts.id).where { Transcripts.id eq transcriptId }.forUpdate().singleOrNull()) {
            "Transcript does not exist"
        }
        val rows = TranscriptSegments.selectAll().where { TranscriptSegments.transcriptId eq transcriptId }
            .orderBy(
                TranscriptSegments.startMillis to SortOrder.ASC,
                TranscriptSegments.endMillis to SortOrder.ASC,
                TranscriptSegments.id to SortOrder.ASC,
            ).toList()
        val text = rows.joinToString("\n") { it[TranscriptSegments.segmentText] }
        val duration = rows.maxOfOrNull { it[TranscriptSegments.endMillis] }?.let { it / 1000.0 }
        Transcripts.update({ Transcripts.id eq transcriptId }) {
            it[Transcripts.fullText] = text
            it[Transcripts.durationSeconds] = duration
        }
        text
    }

    fun findBySession(sessionId: UUID): Transcript? =
        transaction(database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row = Transcripts.selectAll().where { Transcripts.sessionId eq sessionId }.singleOrNull()
                ?: return@transaction null
            val id = row[Transcripts.id]
            val segments = TranscriptSegments.selectAll().where { TranscriptSegments.transcriptId eq id }
                .orderBy(
                    TranscriptSegments.startMillis to SortOrder.ASC,
                    TranscriptSegments.endMillis to SortOrder.ASC,
                    TranscriptSegments.id to SortOrder.ASC,
                ).map {
                    TranscriptSegment(
                        it[TranscriptSegments.startMillis], it[TranscriptSegments.endMillis], it[TranscriptSegments.segmentText],
                        it[TranscriptSegments.userId],
                    )
                }
            Transcript(
                id, sessionId, row[Transcripts.language], row[Transcripts.model], row[Transcripts.fullText],
                row[Transcripts.durationSeconds], row[Transcripts.createdAt].toUtcInstant(), segments,
            )
        }

    private fun upsertTranscript(
        sessionId: UUID,
        language: String?,
        model: String,
        text: String?,
        durationSeconds: Double?,
    ): UUID = transaction(database) {
        Transcripts.upsert(onUpdate = {
            it[Transcripts.language] = language
            it[Transcripts.model] = model
            if (text != null) {
                it[Transcripts.fullText] = text
                it[Transcripts.durationSeconds] = durationSeconds
            }
        }) {
            it[id] = UUID.randomUUID()
            it[Transcripts.sessionId] = sessionId
            it[Transcripts.language] = language
            it[Transcripts.model] = model
            it[fullText] = text
            it[Transcripts.durationSeconds] = durationSeconds
        }
        Transcripts.select(Transcripts.id).where { Transcripts.sessionId eq sessionId }.single()[Transcripts.id]
    }
}
