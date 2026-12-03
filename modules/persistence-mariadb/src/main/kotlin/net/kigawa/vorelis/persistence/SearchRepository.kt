package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LikePattern
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.UUID

data class SearchHit(
    val recordingId: UUID,
    val transcriptId: UUID,
    val segmentId: UUID,
    val startMillis: Long,
    val endMillis: Long,
    val text: String,
    val userId: ULong?,
)

data class SearchResult(val hits: List<SearchHit>)

data class SummaryHit(
    val recordingId: UUID,
    val transcriptId: UUID,
    val summaryId: UUID,
    val excerpt: String,
    val model: String?,
    val createdAt: java.time.Instant,
)

data class SummarySearchResult(val hits: List<SummaryHit>)

/**
 * Full-text search over transcript segments, scoped to a set of Guilds.
 *
 * The current implementation ([MariaDbSearchRepository]) uses `LIKE '%term%'`, which cannot use an index.
 * It is hidden behind this interface so Mroonga / Meilisearch / MySQL ngram can replace it (see ADR 0025).
 */
interface SearchRepository {
    /** [query] must be [MIN_QUERY_LENGTH]..[MAX_QUERY_LENGTH] characters; [guildIds] are internal Guild UUIDs. */
    fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): SearchResult

    /** LIKE partial match over saved meeting minutes (`summaries.text`), scoped to [guildIds]. */
    fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): SummarySearchResult

    companion object {
        const val MIN_QUERY_LENGTH = 1
        const val MAX_QUERY_LENGTH = 100
        const val DEFAULT_MAX_RESULTS = 200
    }
}

/**
 * @param maxResults hard cap on `offset + limit`: no search ever reads or returns beyond this many hits.
 */
class MariaDbSearchRepository internal constructor(
    private val database: Database,
    private val maxResults: Int = SearchRepository.DEFAULT_MAX_RESULTS,
) : SearchRepository {
    init {
        require(maxResults >= 1) { "maxResults must be positive" }
    }

    override fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): SearchResult {
        require(query.codePointCount(0, query.length) in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH) { "Invalid query length" }
        require(limit >= 1 && offset >= 0) { "Invalid paging" }
        val effectiveLimit = minOf(limit.toLong(), maxResults.toLong() - offset).toInt()
        if (guildIds.isEmpty() || effectiveLimit <= 0) return SearchResult(emptyList())
        val pattern = LikePattern("%${escapeLike(query)}%", LIKE_ESCAPE)
        val hits = transaction(database) {
            TranscriptSegments
                .join(Transcripts, JoinType.INNER, TranscriptSegments.transcriptId, Transcripts.id)
                .join(Sessions, JoinType.INNER, Transcripts.sessionId, Sessions.id)
                .select(
                    Sessions.id, Transcripts.id, TranscriptSegments.id, TranscriptSegments.startMillis,
                    TranscriptSegments.endMillis, TranscriptSegments.segmentText, TranscriptSegments.userId,
                )
                .where { (Sessions.guildId inList guildIds) and (TranscriptSegments.segmentText like pattern) }
                .orderBy(
                    Sessions.startedAt to SortOrder.DESC,
                    Sessions.createdAt to SortOrder.DESC,
                    Sessions.id to SortOrder.ASC,
                    TranscriptSegments.startMillis to SortOrder.ASC,
                    TranscriptSegments.id to SortOrder.ASC,
                )
                .limit(effectiveLimit).offset(offset.toLong())
                .map {
                    SearchHit(
                        it[Sessions.id], it[Transcripts.id], it[TranscriptSegments.id], it[TranscriptSegments.startMillis],
                        it[TranscriptSegments.endMillis], it[TranscriptSegments.segmentText], it[TranscriptSegments.userId],
                    )
                }
        }
        return SearchResult(hits)
    }

    override fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): SummarySearchResult {
        require(query.codePointCount(0, query.length) in SearchRepository.MIN_QUERY_LENGTH..SearchRepository.MAX_QUERY_LENGTH) { "Invalid query length" }
        require(limit >= 1 && offset >= 0) { "Invalid paging" }
        val effectiveLimit = minOf(limit.toLong(), maxResults.toLong() - offset).toInt()
        if (guildIds.isEmpty() || effectiveLimit <= 0) return SummarySearchResult(emptyList())
        val pattern = LikePattern("%${escapeLike(query)}%", LIKE_ESCAPE)
        data class Row(
            val recordingId: UUID,
            val transcriptId: UUID,
            val summaryId: UUID,
            val markdown: String,
            val model: String?,
            val createdAt: java.time.Instant,
        )
        val rows = transaction(database) {
            Summaries
                .join(Transcripts, JoinType.INNER, Summaries.transcriptId, Transcripts.id)
                .join(Sessions, JoinType.INNER, Transcripts.sessionId, Sessions.id)
                .select(
                    Sessions.id, Transcripts.id, Summaries.id, Summaries.markdown, Summaries.model, Summaries.createdAt,
                )
                .where { (Sessions.guildId inList guildIds) and (Summaries.markdown like pattern) }
                .orderBy(
                    Sessions.startedAt to SortOrder.DESC,
                    Sessions.createdAt to SortOrder.DESC,
                    Sessions.id to SortOrder.ASC,
                    Summaries.createdAt to SortOrder.DESC,
                    Summaries.id to SortOrder.ASC,
                )
                .limit(effectiveLimit).offset(offset.toLong())
                .map {
                    Row(
                        it[Sessions.id], it[Transcripts.id], it[Summaries.id], it[Summaries.markdown],
                        it[Summaries.model], it[Summaries.createdAt].toUtcInstant(),
                    )
                }
        }
        return SummarySearchResult(rows.map { row ->
            SummaryHit(row.recordingId, row.transcriptId, row.summaryId, excerpt(row.markdown, query), row.model, row.createdAt)
        })
    }

    companion object {
        // Not backslash: ESCAPE '\' is parsed differently depending on NO_BACKSLASH_ESCAPES.
        internal const val LIKE_ESCAPE = '!'
        internal const val SUMMARY_EXCERPT_RADIUS = 120
        internal const val SUMMARY_EXCERPT_MAX = 300

        internal fun escapeLike(term: String): String = buildString {
            for (c in term) {
                if (c == LIKE_ESCAPE || c == '%' || c == '_') append(LIKE_ESCAPE)
                append(c)
            }
        }

        internal fun excerpt(markdown: String, query: String): String {
            val lower = markdown.lowercase()
            val needle = query.trim().lowercase()
            val at = if (needle.isEmpty()) 0 else lower.indexOf(needle)
            if (at < 0) return markdown.take(SUMMARY_EXCERPT_MAX)
            val start = maxOf(0, at - SUMMARY_EXCERPT_RADIUS)
            val end = minOf(markdown.length, at + needle.length + SUMMARY_EXCERPT_RADIUS)
            val prefix = if (start > 0) "…" else ""
            val suffix = if (end < markdown.length) "…" else ""
            val raw = prefix + markdown.substring(start, end).replace(Regex("\\s+"), " ").trim() + suffix
            return if (raw.length <= SUMMARY_EXCERPT_MAX + 2) raw else raw.take(SUMMARY_EXCERPT_MAX) + "…"
        }
    }
}
