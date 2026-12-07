package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.JavaLocalDateTimeColumnType
import org.jetbrains.exposed.v1.javatime.datetime

internal abstract class UuidTable(name: String) : Table(name) {
    val id = javaUUID("id")
    override val primaryKey = PrimaryKey(id)
}

internal object Guilds : UuidTable("guilds") {
    val discordId = ulong("discord_id")
    val nameValue = varchar("name", 255)
}

internal object Channels : UuidTable("channels") {
    val guildId = reference("guild_id", Guilds.id)
    val discordId = ulong("discord_id")
    val nameValue = varchar("name", 255)
}

internal object Sessions : UuidTable("recording_sessions") {
    val guildId = reference("guild_id", Guilds.id)
    val channelId = reference("channel_id", Channels.id)
    val status = enumerationByName<RecordingStatus>("status", 16)
    val createdAt = datetime("created_at").databaseGenerated()
    val startedAt = datetime("started_at").nullable()
    val endedAt = datetime("ended_at").nullable()
}

internal object Participants : UuidTable("recording_participants") {
    val sessionId = reference("session_id", Sessions.id)
    val userId = ulong("user_id")
    val joinedAt = datetime("joined_at")
    val leftAt = datetime("left_at").nullable()
}

internal object Tracks : UuidTable("recording_tracks") {
    val sessionId = reference("session_id", Sessions.id)
    val userId = ulong("user_id")
    val ssrc = uinteger("ssrc")
    val lastSeqNo = long("last_seq_no").nullable()

    /** Discord の表示名（録音時点のスナップショット）。名前を取得できなかった録音では NULL。 */
    val displayName = varchar("display_name", 255).nullable()
}

internal object Segments : UuidTable("recording_segments") {
    val sessionId = reference("session_id", Sessions.id)
    val trackId = reference("track_id", Tracks.id)
    val seqNo = long("seq_no")
    val objectKey = varchar("object_key", 1024)
    val packetCount = long("packet_count")
    val bytes = long("bytes")
    val startMillis = long("start_millis")
    val endMillis = long("end_millis")
}

internal object Gaps : UuidTable("recording_gaps") {
    val sessionId = reference("session_id", Sessions.id)
    val trackId = reference("track_id", Tracks.id).nullable()
    val startMillis = long("start_millis")
    val endMillis = long("end_millis")
    val reason = varchar("reason", 64).default("unknown")
}

internal object Exports : UuidTable("recording_exports") {
    val sessionId = reference("session_id", Sessions.id)
    val trackId = reference("track_id", Tracks.id).nullable()
    val format = varchar("format", 32)
    val objectKey = varchar("object_key", 1024)
    val bytes = long("bytes")
    val createdAt = datetime("created_at").databaseGenerated()
}

internal object Transcripts : UuidTable("transcripts") {
    val sessionId = reference("session_id", Sessions.id)
    val language = varchar("language", 35).nullable()
    val model = text("model").nullable()
    val fullText = text("text").nullable()
    val durationSeconds = double("duration_seconds").nullable()
    val createdAt = datetime("created_at").databaseGenerated()
}

internal object TranscriptSegments : UuidTable("transcript_segments") {
    val transcriptId = reference("transcript_id", Transcripts.id)
    val userId = ulong("user_id").nullable()
    val startMillis = long("start_millis")
    val endMillis = long("end_millis")
    val segmentText = text("text")
}

internal object TranscriptTracks : Table("transcript_tracks") {
    val transcriptId = reference("transcript_id", Transcripts.id)
    val userId = ulong("user_id")
    override val primaryKey = PrimaryKey(transcriptId, userId)
}

internal object Summaries : UuidTable("summaries") {
    val transcriptId = reference("transcript_id", Transcripts.id)
    val markdown = text("text")
    val model = text("model").nullable()
    val createdAt = datetime("created_at").databaseGenerated()
    val updatedAt = datetime("updated_at").databaseGenerated()
}

internal object ChatMessages : UuidTable("chat_messages") {
    val sessionId = reference("session_id", Sessions.id)
    val messageId = ulong("message_id")
    val userId = ulong("user_id")
    val displayName = varchar("display_name", 255).nullable()
    val offsetMillis = long("offset_millis")
    val messageText = text("message_text")
    val createdAt = datetime("created_at").databaseGenerated()
}

internal object Jobs : UuidTable("processing_jobs") {
    val sessionId = javaUUID("session_id").nullable()
    val type = varchar("type", 64)
    val payload = text("payload")
    val idempotencyKey = binary("idempotency_key", 512)
    val status = enumerationByName<JobStatus>("status", 16)
    val runAt = datetime("run_at")
    val startedAt = datetime("started_at").nullable()
    val owner = varchar("owner", 255).nullable()
    val leaseUntil = datetime("lease_until").nullable()
    val attempts = integer("attempts")
    val maxAttempts = integer("max_attempts")
    val lastError = text("last_error").nullable()
}

internal object AuditLogs : UuidTable("audit_logs") {
    val guildId = javaUUID("guild_id").nullable()
    val actorUserId = ulong("actor_user_id").nullable()
    val action = varchar("action", 64)
    val details = text("details")
    val createdAt = datetime("created_at").databaseGenerated()
}

internal val utcNow = CustomFunction("UTC_TIMESTAMP", JavaLocalDateTimeColumnType(), intLiteral(3))

internal object UserConsents : Table("user_consents") {
    val guildId = reference("guild_id", Guilds.id)
    val userId = ulong("user_id")
    val granted = bool("granted")
    val updatedAt = datetime("updated_at")
    override val primaryKey = PrimaryKey(guildId, userId)
}

/** Only the session link is needed here: rows are removed when their recording is deleted. */
internal object RecordingConsents : Table("recording_consents") {
    val sessionId = javaUUID("session_id")
}

/** Only the session link was needed here; the expiry below powers the orphaned-live check. */
internal object RecordingLeases : Table("recording_leases") {
    val sessionId = javaUUID("session_id")
    val leaseUntil = datetime("lease_until")
}

internal object RecordingPolicies : UuidTable("recording_policies") {
    val guildId = javaUUID("guild_id")
    val channelId = javaUUID("channel_id").nullable()
    val settings = text("settings")
    val updatedAt = datetime("updated_at")
}
