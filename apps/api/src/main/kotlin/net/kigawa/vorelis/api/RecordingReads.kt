package net.kigawa.vorelis.api

import net.kigawa.vorelis.persistence.Channel
import net.kigawa.vorelis.persistence.ChatMessage
import net.kigawa.vorelis.persistence.Gap
import net.kigawa.vorelis.persistence.Guild
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingExport
import net.kigawa.vorelis.persistence.RecordingParticipant
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.RecordingTrack
import net.kigawa.vorelis.persistence.Summary
import net.kigawa.vorelis.persistence.Transcript
import java.util.UUID

internal interface RecordingReads {
    fun guildsByDiscordIds(ids: Set<ULong>): List<Guild>
    fun guildsByIds(ids: Set<UUID>): List<Guild>
    fun guild(id: UUID): Guild?
    fun channels(guildId: UUID): List<Channel>
    fun recordings(guildId: UUID, limit: Int, offset: Long): List<RecordingSession>
    /** Active sessions across every guild the caller can access, newest first. */
    fun liveSessions(guildIds: Set<UUID>, statuses: Set<RecordingStatus>, limit: Int): List<RecordingSession> =
        guildIds.flatMap { recordings(it, limit, 0, statuses, null) }
            .sortedByDescending { it.startedAt ?: java.time.Instant.EPOCH }
            .take(limit)
    /** Cross-guild post-processing that stopped progressing, oldest end first. */
    fun stuckSessions(
        guildIds: Set<UUID>, cutoff: java.time.Instant, limit: Int,
    ): List<RecordingSession> = emptyList()
    fun recordings(
        guildId: UUID, limit: Int, offset: Long, statuses: Set<RecordingStatus>?, hasTranscript: Boolean?,
        stuck: Boolean? = null, stuckCutoff: java.time.Instant? = null, silent: Boolean? = null,
        failedJobs: Boolean? = null,
    ): List<RecordingSession> {
        require(statuses == null && hasTranscript == null && stuck == null && silent == null && failedJobs == null) { "filters are not supported by this implementation" }
        return recordings(guildId, limit, offset)
    }
    /** Per-session segment/track counts, so the list can flag silent recordings without N queries. */
    fun segmentCounts(sessionIds: List<UUID>): Map<UUID, Long> = emptyMap()
    fun trackCounts(sessionIds: List<UUID>): Map<UUID, Long> = emptyMap()
    fun recording(id: UUID): RecordingSession?
    fun channel(id: UUID): Channel?
    fun participantCounts(sessionIds: List<UUID>): Map<UUID, Long>
    fun participants(sessionId: UUID): List<RecordingParticipant>
    fun tracks(sessionId: UUID): List<RecordingTrack>
    fun segmentCount(sessionId: UUID): Long
    fun exports(sessionId: UUID): List<RecordingExport>
    fun gaps(sessionId: UUID): List<Gap> = emptyList()
    fun transcript(sessionId: UUID): Transcript?
    fun summary(sessionId: UUID): Summary?
    fun chatMessages(sessionId: UUID): List<ChatMessage> = emptyList()
    /** Background jobs of a recording, oldest first, so the UI can show pipeline progress. */
    fun jobs(sessionId: UUID): List<net.kigawa.vorelis.persistence.Job> = emptyList()
    /**
     * Subset of [sessionIds] with a permanently failed job (attempts exhausted): an artifact may
     * be missing even when the session reads COMPLETED. Used to flag incomplete recordings.
     */
    fun failedJobs(sessionIds: List<UUID>): Set<UUID> = emptySet()
    /**
     * Subset of [sessionIds] whose post-processing will not finish on its own (still processing,
     * ended before [cutoff], no job left to run). Used to flag stuck recordings in the list.
     */
    fun stuckProcessing(
        sessionIds: List<UUID>, cutoff: java.time.Instant,
    ): Set<UUID> = emptySet()
    /**
     * Subset of [sessionIds] still marked live that no bot process owns (no channel lease alive
     * past [cutoff]). Used to tell dead recorders apart from merely silent channels.
     */
    fun orphanedSessions(
        sessionIds: List<UUID>, cutoff: java.time.Instant,
    ): Set<UUID> = emptySet()
    /**
     * Moves an orphaned live session into post-processing (RECORDING → FINALIZING plus the
     * finalize job). Returns false when the status already moved (a bot revived it, or a second
     * operator finished it first) so the caller reports a conflict instead of double-enqueueing.
     */
    fun finishOrphaned(sessionId: UUID, endedAt: java.time.Instant, from: RecordingStatus): Boolean = false
    fun export(sessionId: UUID, exportId: UUID): RecordingExport?
    fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int): net.kigawa.vorelis.persistence.SearchResult
    fun searchSummaries(
        guildIds: Set<UUID>, query: String, limit: Int, offset: Int,
    ): net.kigawa.vorelis.persistence.SummarySearchResult = net.kigawa.vorelis.persistence.SummarySearchResult(emptyList())
    fun auditLogs(
        guildId: UUID, limit: Int, offset: Long, action: String?, actionPrefix: Boolean, from: java.time.Instant?, to: java.time.Instant?,
    ): List<net.kigawa.vorelis.persistence.AuditLog>
}

internal class MariaDbRecordingReads(private val db: MariaDbPersistence) : RecordingReads {
    override fun guildsByDiscordIds(ids: Set<ULong>) = db.guilds.listByDiscordIds(ids)
    override fun guildsByIds(ids: Set<UUID>) = db.guilds.listByIds(ids)
    override fun guild(id: UUID) = db.guilds.find(id)
    override fun channels(guildId: UUID) = db.channels.listByGuild(guildId)
    override fun recordings(guildId: UUID, limit: Int, offset: Long) = db.sessions.listByGuild(guildId, limit, offset)
    override fun liveSessions(guildIds: Set<UUID>, statuses: Set<RecordingStatus>, limit: Int) =
        db.sessions.listLive(guildIds, statuses, limit)
    override fun stuckSessions(guildIds: Set<UUID>, cutoff: java.time.Instant, limit: Int) =
        db.sessions.listStuck(guildIds, cutoff, limit)
    override fun recordings(
        guildId: UUID, limit: Int, offset: Long, statuses: Set<RecordingStatus>?, hasTranscript: Boolean?,
        stuck: Boolean?, stuckCutoff: java.time.Instant?, silent: Boolean?, failedJobs: Boolean?,
    ) = db.sessions.listByGuild(guildId, limit, offset, statuses, hasTranscript, stuck, stuckCutoff, silent, failedJobs)
    override fun segmentCounts(sessionIds: List<UUID>) = db.segments.countBySessions(sessionIds)
    override fun trackCounts(sessionIds: List<UUID>) = db.tracks.countBySessions(sessionIds)
    override fun recording(id: UUID) = db.sessions.find(id)
    override fun channel(id: UUID) = db.channels.find(id)
    override fun participantCounts(sessionIds: List<UUID>) = db.participants.countUsersBySession(sessionIds)
    override fun participants(sessionId: UUID) = db.participants.listBySession(sessionId)
    override fun tracks(sessionId: UUID) = db.tracks.listBySession(sessionId)
    override fun segmentCount(sessionId: UUID) = db.segments.countBySession(sessionId)
    override fun exports(sessionId: UUID) = db.exports.listBySession(sessionId)
    override fun gaps(sessionId: UUID) = db.gaps.listBySession(sessionId)
    override fun transcript(sessionId: UUID) = db.transcripts.findBySession(sessionId)
    override fun summary(sessionId: UUID) = db.summaries.findBySession(sessionId)
    override fun chatMessages(sessionId: UUID) = db.chatMessages.listBySession(sessionId)
    override fun stuckProcessing(sessionIds: List<UUID>, cutoff: java.time.Instant) =
        db.sessions.stuckProcessing(sessionIds, cutoff)
    override fun failedJobs(sessionIds: List<UUID>) = db.sessions.failedJobs(sessionIds)
    override fun orphanedSessions(sessionIds: List<UUID>, cutoff: java.time.Instant) =
        db.sessions.orphanedSessions(sessionIds, cutoff)
    override fun finishOrphaned(sessionId: UUID, endedAt: java.time.Instant, from: RecordingStatus) =
        db.finalizeRecording(sessionId, endedAt, maxAttempts = 12, from = from)
    override fun jobs(sessionId: UUID) = db.jobs.listBySession(
        sessionId,
        listOf(
            net.kigawa.vorelis.persistence.JobTypes.FINALIZE_RECORDING,
            net.kigawa.vorelis.persistence.JobTypes.MIX_AUDIO,
            net.kigawa.vorelis.persistence.JobTypes.TRANSCRIBE_AUDIO,
            net.kigawa.vorelis.persistence.JobTypes.GENERATE_SUMMARY,
        ),
    )
    override fun export(sessionId: UUID, exportId: UUID) = db.exports.findBySession(sessionId, exportId)
    override fun auditLogs(
        guildId: UUID, limit: Int, offset: Long, action: String?, actionPrefix: Boolean, from: java.time.Instant?, to: java.time.Instant?,
    ) = db.auditLogs.search(guildId, limit, offset, action, actionPrefix, from, to)
    override fun search(guildIds: Set<UUID>, query: String, limit: Int, offset: Int) =
        db.search.search(guildIds, query, limit, offset)
    override fun searchSummaries(guildIds: Set<UUID>, query: String, limit: Int, offset: Int) =
        db.search.searchSummaries(guildIds, query, limit, offset)
}
