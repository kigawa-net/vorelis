package net.kigawa.vorelis.api

import kotlinx.serialization.Serializable
import net.kigawa.vorelis.persistence.Channel
import net.kigawa.vorelis.persistence.Gap
import net.kigawa.vorelis.persistence.GapSummary
import net.kigawa.vorelis.persistence.Guild
import net.kigawa.vorelis.persistence.RecordingExport
import net.kigawa.vorelis.persistence.RecordingParticipant
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.RecordingTrack
import net.kigawa.vorelis.persistence.Summary
import net.kigawa.vorelis.persistence.Transcript
import net.kigawa.vorelis.persistence.TranscriptSegment

@Serializable
internal data class HealthResponse(val status: String)

@Serializable
internal data class ErrorResponse(val error: ErrorDetails)

@Serializable
internal data class ErrorDetails(val code: String, val message: String, val fields: Map<String, String>? = null)

@Serializable
internal data class MeResponse(
    val userId: String,
    val guildIds: Set<String>,
    val guilds: List<GuildResponse>,
    val manageGuildIds: Set<String> = emptySet(),
)

@Serializable
internal data class AuditLogResponse(
    val id: String,
    val action: String,
    val actorUserId: String?,
    val details: kotlinx.serialization.json.JsonObject,
    val createdAt: String,
) {
    constructor(log: net.kigawa.vorelis.persistence.AuditLog) : this(
        log.id.toString(), log.action, log.actorUserId?.toString(), log.details, log.createdAt.toString(),
    )
}

@Serializable
internal data class GuildResponse(val id: String, val discordId: String, val name: String) {
    constructor(guild: Guild) : this(guild.id.toString(), guild.discordId.toString(), guild.name)
}

@Serializable
/** [orphaned] is true when no bot process holds the session's channel lease: it will never resume. */
internal data class LiveSessionResponse(
    val id: String,
    val guildId: String,
    val guildName: String,
    val channelId: String,
    val channelName: String,
    val status: RecordingStatus,
    val startedAt: String?,
    val orphaned: Boolean = false,
)

/** A recording in another guild whose post-processing stopped; surfaces in the sidebar and banners. */
@Serializable
internal data class StuckSessionResponse(
    val id: String,
    val guildId: String,
    val guildName: String,
    val channelId: String,
    val channelName: String,
    val status: RecordingStatus,
    val endedAt: String?,
)

@Serializable
internal data class RecordingSummary(
    val id: String,
    val channelId: String,
    val status: RecordingStatus,
    val startedAt: String?,
    val endedAt: String?,
    val participantCount: Long,
    /** True when post-processing stopped progressing (no job left to run) — needs operator attention. */
    val stuck: Boolean = false,
    /** True when still marked live but no bot process holds the channel lease — will never resume. */
    val orphaned: Boolean = false,
    /** True when completed but no audio segment was stored despite received tracks — data loss. */
    val silent: Boolean = false,
    /** True when a pipeline job failed permanently — an artifact (mix/transcript/summary) may be missing. */
    val failedJobs: Boolean = false,
) {
    constructor(
        session: RecordingSession, participantCount: Long, stuck: Boolean = false, orphaned: Boolean = false,
        silent: Boolean = false, failedJobs: Boolean = false,
    ) : this(
        session.id.toString(), session.channelId.toString(), session.status,
        session.startedAt?.toString(), session.endedAt?.toString(), participantCount, stuck, orphaned, silent,
        failedJobs,
    )
}

@Serializable
internal data class RecordingDetail(
    val id: String,
    val channel: ChannelResponse,
    val status: RecordingStatus,
    val startedAt: String?,
    val endedAt: String?,
    val participants: List<ParticipantResponse>,
    val tracks: List<TrackResponse>,
    val segmentCount: Long,
    val exports: List<ExportResponse>,
    val gaps: List<GapResponse>,
    val gapSummary: GapSummaryResponse,
    /** Post-processing pipeline (finalize → mix → transcribe → summary) for progress display. */
    val jobs: List<JobResponse> = emptyList(),
    /** Still marked live but no bot process holds the channel lease: it will never resume. */
    val orphaned: Boolean = false,
    /** Completed but no audio segment was stored despite received tracks: the audio was lost. */
    val silent: Boolean = false,
)

/** One background job of a recording, reduced to what the UI needs. Errors are summarised, not dumped. */
@Serializable
internal data class JobResponse(
    val type: String,
    val status: String,
    val attempts: Int,
    val maxAttempts: Int,
    val runAt: String,
    val failed: Boolean,
) {
    constructor(job: net.kigawa.vorelis.persistence.Job) : this(
        job.type, job.status.name, job.attempts, job.maxAttempts, job.runAt.toString(),
        // FAILED is terminal either way: failPermanently() ends a job before the attempt limit too.
        job.status == net.kigawa.vorelis.persistence.JobStatus.FAILED,
    )
}

@Serializable
internal data class GapResponse(
    val id: String,
    val trackId: String?,
    val startMillis: Long,
    val endMillis: Long,
    val reason: String,
) {
    constructor(gap: Gap) : this(gap.id.toString(), gap.trackId?.toString(), gap.startMillis, gap.endMillis, gap.reason)
}

@Serializable
internal data class GapSummaryResponse(val count: Int, val totalMillis: Long, val longestMillis: Long) {
    constructor(summary: GapSummary) : this(summary.count, summary.totalMillis, summary.longestMillis)
}

@Serializable
internal data class ChannelResponse(val id: String, val discordId: String, val name: String) {
    constructor(channel: Channel) : this(channel.id.toString(), channel.discordId.toString(), channel.name)
}

@Serializable
internal data class ParticipantResponse(
    val id: String,
    val userId: String,
    val joinedAt: String,
    val leftAt: String?,
) {
    constructor(participant: RecordingParticipant) : this(
        participant.id.toString(), participant.userId.toString(),
        participant.joinedAt.toString(), participant.leftAt?.toString(),
    )
}

@Serializable
internal data class TrackResponse(
    val id: String,
    val userId: String,
    val ssrc: UInt,
    val lastSeqNo: Long?,
    val displayName: String? = null,
) {
    constructor(track: RecordingTrack) : this(
        track.id.toString(), track.userId.toString(), track.ssrc, track.lastSeqNo, track.displayName,
    )
}

@Serializable
internal data class ExportResponse(
    val id: String,
    val trackId: String?,
    val format: String,
    val bytes: Long,
    val createdAt: String,
) {
    constructor(export: RecordingExport) : this(
        export.id.toString(), export.trackId?.toString(), export.format, export.bytes, export.createdAt.toString(),
    )
}

@Serializable
internal data class DeletionAcceptedResponse(val status: String)

@Serializable
internal data class RequeueAcceptedResponse(val status: String, val queued: List<String>)

@Serializable
internal data class FinishAcceptedResponse(val status: String)

@Serializable
internal data class DownloadResponse(val url: String, val expiresInSeconds: Long)

@Serializable
internal data class TranscriptResponse(
    val language: String?,
    val model: String?,
    val text: String?,
    val durationSeconds: Double?,
    val segments: List<TranscriptSegmentResponse>,
    /** Speaker ID (string) to Discord display name, for the speakers whose name was recorded. */
    val userNames: Map<String, String> = emptyMap(),
) {
    constructor(transcript: Transcript) : this(
        transcript.language, transcript.model, transcript.text, transcript.durationSeconds,
        transcript.segments.map(::TranscriptSegmentResponse),
    )

    constructor(transcript: Transcript, userNames: Map<String, String>) : this(
        transcript.language, transcript.model, transcript.text, transcript.durationSeconds,
        transcript.segments.map(::TranscriptSegmentResponse), userNames,
    )
}

@Serializable
internal data class TranscriptSegmentResponse(
    val startMillis: Long,
    val endMillis: Long,
    val text: String,
    val userId: String? = null,
) {
    constructor(segment: TranscriptSegment) : this(segment.startMillis, segment.endMillis, segment.text, segment.userId?.toString())
}

@Serializable
internal data class SummaryResponse(val model: String?, val markdown: String, val createdAt: String) {
    constructor(summary: Summary) : this(summary.model, summary.markdown, summary.createdAt.toString())
}

@Serializable
internal data class ChatMessageResponse(
    val id: String,
    val messageId: String,
    val userId: String,
    val displayName: String?,
    val offsetMillis: Long,
    val text: String,
    val createdAt: String,
) {
    constructor(message: net.kigawa.vorelis.persistence.ChatMessage) : this(
        message.id.toString(), message.messageId.toString(), message.userId.toString(),
        message.displayName, message.offsetMillis, message.text, message.createdAt.toString(),
    )
}

@Serializable
internal data class SearchResultResponse(
    val recordingId: String,
    val transcriptId: String,
    val segmentId: String,
    val startMillis: Long,
    val endMillis: Long,
    val text: String,
    val userId: String?,
) {
    constructor(hit: net.kigawa.vorelis.persistence.SearchHit) : this(
        hit.recordingId.toString(), hit.transcriptId.toString(), hit.segmentId.toString(),
        hit.startMillis, hit.endMillis, hit.text, hit.userId?.toString(),
    )
}

@Serializable
internal data class SearchResponse(val query: String, val results: List<SearchResultResponse>)

@Serializable
internal data class SummarySearchResultResponse(
    val recordingId: String,
    val transcriptId: String,
    val summaryId: String,
    val excerpt: String,
    val model: String?,
    val createdAt: String,
) {
    constructor(hit: net.kigawa.vorelis.persistence.SummaryHit) : this(
        hit.recordingId.toString(), hit.transcriptId.toString(), hit.summaryId.toString(),
        hit.excerpt, hit.model, hit.createdAt.toString(),
    )
}

@Serializable
internal data class SummarySearchResponse(val query: String, val results: List<SummarySearchResultResponse>)
