package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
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

data class TranscriptSegment(val startMillis: Long, val endMillis: Long, val text: String)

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
            this[TranscriptSegments.startMillis] = segment.startMillis
            this[TranscriptSegments.endMillis] = segment.endMillis
            this[TranscriptSegments.segmentText] = segment.text
        }
        Unit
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
