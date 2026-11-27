package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.util.UUID

data class Summary(
    val id: UUID,
    val transcriptId: UUID,
    val markdown: String,
    val model: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

class SummaryRepository internal constructor(private val database: Database) {
    fun upsert(transcriptId: UUID, markdown: String, model: String): Unit = transaction(database) {
        Summaries.upsert(onUpdate = {
            it[Summaries.markdown] = markdown
            it[Summaries.model] = model
            it[Summaries.updatedAt] = utcNow
        }) {
            it[id] = UUID.randomUUID()
            it[Summaries.transcriptId] = transcriptId
            it[Summaries.markdown] = markdown
            it[Summaries.model] = model
        }
    }

    fun findByTranscript(transcriptId: UUID): Summary? = transaction(database) {
        Summaries.selectAll().where { Summaries.transcriptId eq transcriptId }.singleOrNull()?.toSummary()
    }

    fun findBySession(sessionId: UUID): Summary? = transaction(database) {
        (Summaries innerJoin Transcripts).select(Summaries.columns).where { Transcripts.sessionId eq sessionId }
            .singleOrNull()?.toSummary()
    }

    private fun ResultRow.toSummary() = Summary(
        this[Summaries.id], this[Summaries.transcriptId], this[Summaries.markdown], this[Summaries.model],
        this[Summaries.createdAt].toUtcInstant(), this[Summaries.updatedAt].toUtcInstant(),
    )
}
