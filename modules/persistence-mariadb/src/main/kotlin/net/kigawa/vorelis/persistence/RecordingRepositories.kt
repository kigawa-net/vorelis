package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.countDistinct
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.not
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

enum class RecordingStatus {
    IDLE, CONNECTING, RECORDING, RECONNECTING, FINALIZING, PROCESSING, COMPLETED, FAILED
}

data class RecordingSession(
    val id: UUID,
    val guildId: UUID,
    val channelId: UUID,
    val status: RecordingStatus,
    val createdAt: Instant,
    val startedAt: Instant?,
    val endedAt: Instant?,
)

class RecordingSessionRepository internal constructor(private val database: Database) {
    fun create(guildId: UUID, channelId: UUID): RecordingSession = transaction(database) {
        val sessionId = UUID.randomUUID()
        Sessions.insert {
            it[id] = sessionId
            it[Sessions.guildId] = guildId
            it[Sessions.channelId] = channelId
            it[status] = RecordingStatus.IDLE
        }
        Sessions.selectAll().where { Sessions.id eq sessionId }.single().toSession()
    }

    fun find(id: UUID): RecordingSession? = transaction(database) {
        Sessions.selectAll().where { Sessions.id eq id }.singleOrNull()?.toSession()
    }

    fun findByGuilds(id: UUID, guildIds: Set<UUID>): RecordingSession? = transaction(database) {
        Sessions.selectAll().where { (Sessions.id eq id) and (Sessions.guildId inList guildIds) }
            .singleOrNull()?.toSession()
    }

    fun listByGuild(guildId: UUID, limit: Int = 100, offset: Long = 0): List<RecordingSession> =
        listByGuild(guildId, limit, offset, null, null)

    /** Active sessions in any of [guildIds], newest first. Used for the cross-guild live overview. */
    fun listLive(guildIds: Set<UUID>, statuses: Set<RecordingStatus>, limit: Int): List<RecordingSession> {
        if (guildIds.isEmpty() || statuses.isEmpty()) return emptyList()
        return transaction(database) {
            Sessions.selectAll()
                .where { (Sessions.guildId inList guildIds) and (Sessions.status inList statuses) }
                .orderBy(Sessions.startedAt to SortOrder.DESC, Sessions.id to SortOrder.DESC)
                .limit(limit).map { it.toSession() }
        }
    }

    /**
     * [statuses] null = any status; [hasTranscript] null = any, true = only sessions with a transcript,
     * false = only without. [stuck] null = any, true = only post-processing that stopped progressing,
     * false = only the rest; it needs [stuckCutoff] (the age threshold). [failedJobs] null = any,
     * true = only sessions with a permanently failed job, false = only the rest.
     */
    fun listByGuild(
        guildId: UUID, limit: Int, offset: Long, statuses: Set<RecordingStatus>?, hasTranscript: Boolean?,
        stuck: Boolean? = null, stuckCutoff: Instant? = null, silent: Boolean? = null,
        failedJobs: Boolean? = null,
    ): List<RecordingSession> {
        require(stuck == null || stuckCutoff != null) { "A stuck cutoff is required to filter by it" }
        if (statuses != null && statuses.isEmpty()) return emptyList()
        return transaction(database) {
            var condition: Op<Boolean> = Sessions.guildId eq guildId
            if (statuses != null) condition = condition and (Sessions.status inList statuses)
            if (hasTranscript != null) {
                val exists = exists(Transcripts.selectAll().where { Transcripts.sessionId eq Sessions.id })
                condition = condition and (if (hasTranscript) exists else not(exists))
            }
            if (stuck != null && stuckCutoff != null) {
                condition = condition and (if (stuck) stuckCondition(stuckCutoff) else notStuckCondition(stuckCutoff))
            }
            if (silent != null) {
                condition = condition and (if (silent) silentCondition() else not(silentCondition()))
            }
            if (failedJobs != null) {
                condition = condition and (if (failedJobs) failedJobsCondition() else not(failedJobsCondition()))
            }
            Sessions.selectAll().where { condition }
                .orderBy(Sessions.startedAt to SortOrder.DESC, Sessions.id to SortOrder.DESC)
                .limit(limit).offset(offset).map { it.toSession() }
        }
    }

    /**
     * Stuck post-processing across every guild the caller belongs to, oldest end first. Used by the
     * cross-guild overview so a stalled recording is visible without opening each guild's list.
     */
    fun listStuck(guildIds: Set<UUID>, cutoff: Instant, limit: Int): List<RecordingSession> {
        if (guildIds.isEmpty()) return emptyList()
        return transaction(database) {
            Sessions.selectAll()
                .where { (Sessions.guildId inList guildIds) and stuckCondition(cutoff) }
                .orderBy(Sessions.endedAt to SortOrder.ASC, Sessions.id to SortOrder.ASC)
                .limit(limit).map { it.toSession() }
        }
    }

    /**
     * FINALIZING/PROCESSING のまま、そのセッションを処理する PENDING/RUNNING ジョブが無い件数。
     * ワーカーの停止や finalize 失敗でセッションだけ残った状態を検知する（API の stuck と同じ定義）。
     * FINALIZING への遷移は常に finalize ジョブの投入と同一トランザクションなので、
     * 健全な録音がここに数えられることはない。
     */
    /**
     * COMPLETED なのにセグメントが 1 件も無い件数。トラックがある（＝パケットは届いた）のに
     * 音声が残っていない録音で、取りこぼしは自然回復しない。空チャンネルでの無音録音は
     * トラックが無いのでここには数えない。
     */
    fun countSilentSessions(): Long = transaction(database) {
        Sessions.selectAll().where {
            (Sessions.status eq RecordingStatus.COMPLETED) and
                exists(Tracks.selectAll().where { Tracks.sessionId eq Sessions.id }) and
                not(exists(Segments.selectAll().where { Segments.sessionId eq Sessions.id }))
        }.count()
    }

    fun countStuckProcessing(): Long = transaction(database) {
        Sessions.selectAll().where {
            (Sessions.status inList listOf(RecordingStatus.FINALIZING, RecordingStatus.PROCESSING)) and not(
                exists(
                    Jobs.selectAll().where {
                        (Jobs.sessionId eq Sessions.id) and
                            (Jobs.status inList listOf(JobStatus.PENDING, JobStatus.RUNNING))
                    },
                ),
            )
        }.count()
    }

    /**
     * 終端状態（COMPLETED/FAILED）なのに恒久失敗ジョブが残っている件数。パイプラインは止まったが
     * 成果物（ミックス・文字起こし・議事録）が欠けている可能性があり、再投入しないと直らない。
     * 処理中のセッションは数えない（stuck 側の守備範囲で、そちらはジョブが尽きたら検知する）。
     */
    fun countIncompleteSessions(): Long = transaction(database) {
        Sessions.selectAll().where {
            (Sessions.status inList listOf(RecordingStatus.COMPLETED, RecordingStatus.FAILED)) and
                failedJobsCondition()
        }.count()
    }

    /**
     * Among [sessionIds] those with a permanently failed pipeline job (finalize/mix/transcribe/
     * summary): the artifact for that stage may be missing even when the session reads COMPLETED.
     * Mirrors [stuckProcessing] so the list can flag them without N queries.
     */
    fun failedJobs(sessionIds: Collection<UUID>): Set<UUID> {
        if (sessionIds.isEmpty()) return emptySet()
        return transaction(database) {
            Sessions.select(Sessions.id).where {
                (Sessions.id inList sessionIds) and failedJobsCondition()
            }.map { it[Sessions.id] }.toSet()
        }
    }

    /**
     * Among [sessionIds] those that will not finish on their own: still in post-processing, ended
     * before [cutoff], and with no job left to run. Mirrors [countStuckProcessing] with a time
     * threshold so the recording list can flag them without a query per row.
     */
    fun stuckProcessing(sessionIds: Collection<UUID>, cutoff: Instant): Set<UUID> {
        if (sessionIds.isEmpty()) return emptySet()
        return transaction(database) {
            Sessions.select(Sessions.id).where {
                (Sessions.id inList sessionIds) and
                    (Sessions.status inList listOf(RecordingStatus.FINALIZING, RecordingStatus.PROCESSING)) and
                    Sessions.endedAt.isNotNull() and (Sessions.endedAt less cutoff.toUtcDateTime()) and
                    not(
                        exists(
                            Jobs.selectAll().where {
                                (Jobs.sessionId eq Sessions.id) and
                                    (Jobs.status inList listOf(JobStatus.PENDING, JobStatus.RUNNING))
                            },
                        ),
                    )
            }.map { it[Sessions.id] }.toSet()
        }
    }

    /**
     * Among [sessionIds] those no bot process owns: still marked live, but with no recording lease
     * whose expiry is still in the future. A dead or evicted recorder leaves exactly this behind,
     * and unlike a silent voice channel it will never resume on its own.
     */
    fun orphanedSessions(sessionIds: Collection<UUID>, cutoff: Instant): Set<UUID> {
        if (sessionIds.isEmpty()) return emptySet()
        return transaction(database) {
            Sessions.select(Sessions.id).where {
                (Sessions.id inList sessionIds) and (Sessions.status inList liveSessionStatuses) and
                    not(liveLeaseCondition(cutoff))
            }.map { it[Sessions.id] }.toSet()
        }
    }

    /**
     * Live sessions no bot process owns, for the `vorelis.sessions.orphaned` gauge. [cutoff] is
     * normally now: a live holder renews every few seconds against a tens-of-seconds TTL, so any
     * expiry older than minutes means the process is gone (the alert's `for:` absorbs flakes).
     */
    fun countOrphanedSessions(statuses: Set<RecordingStatus>, cutoff: Instant): Long = transaction(database) {
        if (statuses.isEmpty()) return@transaction 0L
        Sessions.selectAll().where {
            (Sessions.status inList statuses) and not(liveLeaseCondition(cutoff))
        }.count()
    }

    fun transition(id: UUID, expected: RecordingStatus, next: RecordingStatus): Boolean = transaction(database) {
        Sessions.update({ (Sessions.id eq id) and (Sessions.status eq expected) }) {
            it[status] = next
        } == 1
    }

    fun setStartedAt(id: UUID, time: Instant): Boolean = transaction(database) {
        Sessions.update({ Sessions.id eq id }) { it[startedAt] = time.toUtcDateTime() } == 1
    }

    fun setEndedAt(id: UUID, time: Instant): Boolean = transaction(database) {
        Sessions.update({ Sessions.id eq id }) { it[endedAt] = time.toUtcDateTime() } == 1
    }

    private fun ResultRow.toSession() = RecordingSession(
        this[Sessions.id], this[Sessions.guildId], this[Sessions.channelId], this[Sessions.status],
        this[Sessions.createdAt].toUtcInstant(), this[Sessions.startedAt]?.toUtcInstant(),
        this[Sessions.endedAt]?.toUtcInstant(),
    )
}

data class RecordingParticipant(val id: UUID, val userId: ULong, val joinedAt: Instant, val leftAt: Instant?)

class ParticipantRepository internal constructor(private val database: Database) {
    fun listBySession(sessionId: UUID): List<RecordingParticipant> = transaction(database) {
        Participants.selectAll().where { Participants.sessionId eq sessionId }
            .orderBy(Participants.joinedAt to SortOrder.ASC, Participants.id to SortOrder.ASC)
            .map {
                RecordingParticipant(
                    it[Participants.id], it[Participants.userId], it[Participants.joinedAt].toUtcInstant(),
                    it[Participants.leftAt]?.toUtcInstant(),
                )
            }
    }

    fun countUsersBySession(sessionIds: List<UUID>): Map<UUID, Long> = transaction(database) {
        val userCount = Participants.userId.countDistinct()
        Participants.select(Participants.sessionId, userCount)
            .where { Participants.sessionId inList sessionIds }
            .groupBy(Participants.sessionId)
            .associate { it[Participants.sessionId] to it[userCount] }
    }

    fun join(sessionId: UUID, userId: ULong, joinedAt: Instant): UUID = transaction(database) {
        val participantId = UUID.randomUUID()
        Participants.insert {
            it[id] = participantId
            it[Participants.sessionId] = sessionId
            it[Participants.userId] = userId
            it[Participants.joinedAt] = joinedAt.toUtcDateTime()
        }
        participantId
    }

    fun leave(participantId: UUID, leftAt: Instant): Boolean = transaction(database) {
        Participants.update({ (Participants.id eq participantId) and Participants.leftAt.isNull() }) {
            it[Participants.leftAt] = leftAt.toUtcDateTime()
        } == 1
    }
}

data class RecordingTrack(
    val id: UUID,
    val sessionId: UUID,
    val userId: ULong,
    val ssrc: UInt,
    val lastSeqNo: Long?,
    /** Discord の表示名（録音時点）。取得できなかった場合は null。 */
    val displayName: String? = null,
)

class TrackRepository internal constructor(private val database: Database) {
    fun listBySession(sessionId: UUID): List<RecordingTrack> = transaction(database) {
        Tracks.selectAll().where { Tracks.sessionId eq sessionId }
            .orderBy(Tracks.id to SortOrder.ASC).map { it.toTrack() }
    }

    fun countBySessions(sessionIds: List<UUID>): Map<UUID, Long> {
        if (sessionIds.isEmpty()) return emptyMap()
        return transaction(database) {
            val count = Tracks.id.count()
            Tracks.select(Tracks.sessionId, count)
                .where { Tracks.sessionId inList sessionIds }
                .groupBy(Tracks.sessionId)
                .associate { it[Tracks.sessionId] to it[count] }
        }
    }

    fun upsert(sessionId: UUID, userId: ULong, ssrc: UInt, displayName: String? = null): RecordingTrack =
        transaction(database) {
            Tracks.upsert(
                onUpdate = {
                    it[Tracks.id] = Tracks.id
                    if (displayName != null) it[Tracks.displayName] = displayName
                },
            ) {
                it[id] = UUID.randomUUID()
                it[Tracks.sessionId] = sessionId
                it[Tracks.userId] = userId
                it[Tracks.ssrc] = ssrc
                it[Tracks.displayName] = displayName
            }
            Tracks.selectAll().where {
                (Tracks.sessionId eq sessionId) and (Tracks.userId eq userId) and (Tracks.ssrc eq ssrc)
            }.single().toTrack()
        }

    fun find(id: UUID): RecordingTrack? = transaction(database) {
        Tracks.selectAll().where { Tracks.id eq id }.singleOrNull()?.toTrack()
    }

    fun updateLastSequence(trackId: UUID, seqNo: Long): Boolean = transaction(database) {
        require(seqNo >= 0) { "Sequence number must be nonnegative" }
        Tracks.update({
            (Tracks.id eq trackId) and (Tracks.lastSeqNo.isNull() or (Tracks.lastSeqNo less seqNo))
        }) {
            it[lastSeqNo] = seqNo
        } == 1
    }

    private fun ResultRow.toTrack() = RecordingTrack(
        this[Tracks.id], this[Tracks.sessionId], this[Tracks.userId], this[Tracks.ssrc], this[Tracks.lastSeqNo],
        this[Tracks.displayName],
    )
}

data class SegmentMetadata(
    val sessionId: UUID,
    val trackId: UUID,
    val seqNo: Long,
    val objectKey: String,
    val packetCount: Long,
    val bytes: Long,
    val startMillis: Long,
    val endMillis: Long,
)

data class StoredSegment(
    val userId: ULong,
    val seqNo: Long,
    val objectKey: String,
    val bytes: Long,
    val startMillis: Long,
    val endMillis: Long,
    val packetCount: Long,
)

class SegmentRepository internal constructor(private val database: Database) {
    fun countBySession(sessionId: UUID): Long = transaction(database) {
        Segments.selectAll().where { Segments.sessionId eq sessionId }.count()
    }

    fun countBySessions(sessionIds: List<UUID>): Map<UUID, Long> {
        if (sessionIds.isEmpty()) return emptyMap()
        return transaction(database) {
            val count = Segments.id.count()
            Segments.select(Segments.sessionId, count)
                .where { Segments.sessionId inList sessionIds }
                .groupBy(Segments.sessionId)
                .associate { it[Segments.sessionId] to it[count] }
        }
    }

    fun listBySession(sessionId: UUID): List<StoredSegment> = transaction(database) {
        Segments.innerJoin(Tracks, { Segments.trackId }, { Tracks.id })
            .select(Tracks.userId, Segments.seqNo, Segments.objectKey, Segments.bytes,
                Segments.startMillis, Segments.endMillis, Segments.packetCount)
            .where { Segments.sessionId eq sessionId }
            .orderBy(Segments.seqNo to SortOrder.ASC, Segments.id to SortOrder.ASC)
            .map {
                StoredSegment(it[Tracks.userId], it[Segments.seqNo], it[Segments.objectKey], it[Segments.bytes],
                    it[Segments.startMillis], it[Segments.endMillis], it[Segments.packetCount])
            }
    }

    fun findObjectKey(sessionId: UUID, trackId: UUID, seqNo: Long): String? = transaction(database) {
        Segments.select(Segments.objectKey).where { segmentIdentity(sessionId, trackId, seqNo) }
            .singleOrNull()?.get(Segments.objectKey)
    }

    /** Returns the existing ID on retry and preserves the original metadata. */
    fun register(segment: SegmentMetadata): UUID = transaction(database) {
        Segments.upsert(onUpdate = { it[Segments.id] = Segments.id }) {
            it[id] = UUID.randomUUID()
            it[sessionId] = segment.sessionId
            it[trackId] = segment.trackId
            it[seqNo] = segment.seqNo
            it[objectKey] = segment.objectKey
            it[packetCount] = segment.packetCount
            it[bytes] = segment.bytes
            it[startMillis] = segment.startMillis
            it[endMillis] = segment.endMillis
        }
        Segments.select(Segments.id).where { segmentIdentity(segment.sessionId, segment.trackId, segment.seqNo) }
            .single()[Segments.id]
    }

    private fun segmentIdentity(sessionId: UUID, trackId: UUID, seqNo: Long) =
        (Segments.sessionId eq sessionId) and (Segments.trackId eq trackId) and (Segments.seqNo eq seqNo)
}

/** A recorded loss of audio. [trackId] is null for a session-level gap that cannot be tied to a speaker. */
data class Gap(val id: UUID, val trackId: UUID?, val startMillis: Long, val endMillis: Long, val reason: String) {
    val durationMillis: Long get() = (endMillis - startMillis).coerceAtLeast(0)
}

/** Totals over [Gap.durationMillis]; overlapping gaps are summed, not merged. */
data class GapSummary(val count: Int, val totalMillis: Long, val longestMillis: Long)

fun List<Gap>.summarize() = GapSummary(size, sumOf { it.durationMillis }, maxOfOrNull { it.durationMillis } ?: 0)

class GapRepository internal constructor(private val database: Database) {
    /** Gaps of a session ordered by start time (ties by end time, then ID, for a stable order). */
    fun listBySession(sessionId: UUID): List<Gap> = transaction(database) {
        Gaps.selectAll().where { Gaps.sessionId eq sessionId }
            .orderBy(Gaps.startMillis to SortOrder.ASC, Gaps.endMillis to SortOrder.ASC, Gaps.id to SortOrder.ASC)
            .map { Gap(it[Gaps.id], it[Gaps.trackId], it[Gaps.startMillis], it[Gaps.endMillis], it[Gaps.reason]) }
    }

    fun record(sessionId: UUID, trackId: UUID, startMillis: Long, endMillis: Long): UUID = transaction(database) {
        val gapId = UUID.randomUUID()
        Gaps.insert {
            it[id] = gapId
            it[Gaps.sessionId] = sessionId
            it[Gaps.trackId] = trackId
            it[Gaps.startMillis] = startMillis
            it[Gaps.endMillis] = endMillis
        }
        gapId
    }

    /** A gap tied to a track, e.g. lost packets. An empty range is widened to 1 ms so start < end always holds. */
    fun recordTrackGap(
        sessionId: UUID,
        trackId: UUID,
        startMillis: Long,
        endMillis: Long,
        reason: String = "unknown",
    ): UUID {
        require(reason.isNotBlank() && reason.length <= 64) { "Gap reason must be 1-64 characters" }
        require(endMillis >= startMillis) { "Gap end must not precede its start" }
        val end = if (endMillis == startMillis) startMillis + 1 else endMillis
        return transaction(database) {
            val gapId = UUID.randomUUID()
            Gaps.insert {
                it[id] = gapId
                it[Gaps.sessionId] = sessionId
                it[Gaps.trackId] = trackId
                it[Gaps.startMillis] = startMillis
                it[Gaps.endMillis] = end
                it[Gaps.reason] = reason
            }
            gapId
        }
    }

    /** A gap that cannot be tied to a track (track_id NULL), such as a lost voice connection. */
    fun recordSessionGap(sessionId: UUID, startMillis: Long, endMillis: Long, reason: String): UUID {
        require(reason.isNotBlank() && reason.length <= 64) { "Gap reason must be 1-64 characters" }
        return transaction(database) {
            val gapId = UUID.randomUUID()
            Gaps.insert {
                it[id] = gapId
                it[Gaps.sessionId] = sessionId
                it[Gaps.trackId] = null
                it[Gaps.startMillis] = startMillis
                it[Gaps.endMillis] = endMillis
                it[Gaps.reason] = reason
            }
            gapId
        }
    }
}

/**
 * Post-processing that ended before [cutoff] and has no job left to run: it will not finish by
 * itself. Same definition as `countStuckProcessing`, with the age limit so a recording that just
 * stopped is not flagged while its jobs are still being queued.
 */
private fun stuckCondition(cutoff: Instant): Op<Boolean> =
    (Sessions.status inList listOf(RecordingStatus.FINALIZING, RecordingStatus.PROCESSING)) and
        Sessions.endedAt.isNotNull() and (Sessions.endedAt less cutoff.toUtcDateTime()) and
        not(activeJobCondition())

/**
 * COMPLETED なのにセグメントが無く、トラックはある行。パケットは届いたのに音声が
 * 残っていない取りこぼしで、自然回復しない（[countSilentSessions] と同じ定義）。
 * 使う列は nullable でないため、補集合は単なる NOT でよい。
 */
private fun silentCondition(): Op<Boolean> =
    (Sessions.status eq RecordingStatus.COMPLETED) and
        exists(Tracks.selectAll().where { Tracks.sessionId eq Sessions.id }) and
        not(exists(Segments.selectAll().where { Segments.sessionId eq Sessions.id }))

/**
 * 工程（finalize/mix/transcribe/summary）の恒久失敗のうち、その工程の成果物が実際に欠いている
 * ものだけを示す（ADR 0053）。per-segment（TRANSCRIBE_SEGMENT/UPLOAD_SEGMENT）の失敗は
 * 最終工程が成功していれば成果物は完成するので対象外。
 *
 * 成果物ベースにしないと、同キーの再実行が成功して成果物が揃った後も、
 * 古い FAILED 行が残って false positive になる（2026-12-20 の d5f22472:
 * GENERATE_SUMMARY が 1 本 FAILED で残る一方、議事録は生成済みだった）。
 */
private fun failedJobCondition(type: String): Op<Boolean> = exists(
    Jobs.selectAll().where {
        (Jobs.sessionId eq Sessions.id) and (Jobs.status eq JobStatus.FAILED) and (Jobs.type eq type)
    },
)

private fun transcriptExists(): Op<Boolean> =
    exists(Transcripts.selectAll().where { Transcripts.sessionId eq Sessions.id })

private fun summaryExists(): Op<Boolean> =
    exists((Summaries innerJoin Transcripts).selectAll().where { Transcripts.sessionId eq Sessions.id })

private fun exportExists(): Op<Boolean> =
    exists(Exports.selectAll().where { Exports.sessionId eq Sessions.id })

private fun failedJobsCondition(): Op<Boolean> =
    (failedJobCondition(JobTypes.GENERATE_SUMMARY) and not(summaryExists())) or
        (failedJobCondition(JobTypes.TRANSCRIBE_AUDIO) and not(transcriptExists())) or
        ((failedJobCondition(JobTypes.MIX_AUDIO) or failedJobCondition(JobTypes.FINALIZE_RECORDING)) and
            not(exportExists()))

/** The complement of [stuckCondition]; written out because NOT NULL would drop running recordings. */
private fun notStuckCondition(cutoff: Instant): Op<Boolean> =
    not(Sessions.status inList listOf(RecordingStatus.FINALIZING, RecordingStatus.PROCESSING)) or
        Sessions.endedAt.isNull() or (Sessions.endedAt greaterEq cutoff.toUtcDateTime()) or activeJobCondition()

private fun activeJobCondition() = exists(
    Jobs.selectAll().where {
        (Jobs.sessionId eq Sessions.id) and
            (Jobs.status inList listOf(JobStatus.PENDING, JobStatus.RUNNING))
    },
)

/** Statuses the live overview polls: a session in one of these should have a bot behind it. */
private val liveSessionStatuses =
    listOf(RecordingStatus.RECORDING, RecordingStatus.RECONNECTING, RecordingStatus.CONNECTING)

/** True while some bot process holds this session's channel lease (expiry still in the future). */
private fun liveLeaseCondition(cutoff: Instant): Op<Boolean> = exists(
    RecordingLeases.selectAll().where {
        (RecordingLeases.sessionId eq Sessions.id) and
            (RecordingLeases.leaseUntil greaterEq cutoff.toUtcDateTime())
    },
)

internal fun Instant.toUtcDateTime(): LocalDateTime =
    LocalDateTime.ofInstant(truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC)

internal fun LocalDateTime.toUtcInstant(): Instant = toInstant(ZoneOffset.UTC)
