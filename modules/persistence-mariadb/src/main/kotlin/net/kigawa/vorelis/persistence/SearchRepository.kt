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

/**
 * Full-text search over transcript segments, scoped to a set of Guilds.
 *
 * The current implementation ([MariaDbSearchRepository]) uses `LIKE '%term%'`, which cannot use an index.
 * It is hidden behind this interface so Mroonga / Meilisearch / MySQL ngram can replace it (see ADR 0025).
 */
interface SearchRepository {
    /** [query] must be [MIN_QUERY_LENGTH]..[MAX_QUERY_LENGTH] characters; [guildIds] are internal Guild UUIDs. */
    fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): SearchResult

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

    companion object {
        // Not backslash: ESCAPE '\' is parsed differently depending on NO_BACKSLASH_ESCAPES.
        internal const val LIKE_ESCAPE = '!'

        internal fun escapeLike(term: String): String = buildString {
            for (c in term) {
                if (c == LIKE_ESCAPE || c == '%' || c == '_') append(LIKE_ESCAPE)
                append(c)
            }
        }
    }
}
