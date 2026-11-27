package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.webhook.ExportPayload
import net.kigawa.vorelis.webhook.RecordingPayload
import net.kigawa.vorelis.webhook.WebhookEvents
import net.kigawa.vorelis.webhook.WebhookPayload
import net.kigawa.vorelis.webhook.WebhookSender
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Delivers a signed webhook. The delivery ID is the job ID, so retries of one job are recognizable as
 * duplicates by the receiver (delivery is at-least-once).
 */
class SendWebhookHandler(
    private val persistence: MariaDbPersistence,
    private val sender: WebhookSender,
    private val clock: Clock = Clock.systemUTC(),
) : JobHandler {
    override val type = JobTypes.SEND_WEBHOOK

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val payload = parse(job)
        val sessionId = UUID.fromString(payload.sessionId)
        val recording = when (payload.event) {
            WebhookEvents.RECORDING_COMPLETED -> completed(sessionId)
            else -> deleted(sessionId, payload)
        }
        val body = WebhookPayload(payload.event, job.id.toString(), clock.instant().toString(), recording).toJson()
        sender.send(payload.event, job.id, body)
    }

    private fun completed(sessionId: UUID): RecordingPayload {
        val session = persistence.sessions.find(sessionId) ?: throw RecordingSessionNotFoundException()
        val guild = checkNotNull(persistence.guilds.find(session.guildId))
        val channel = checkNotNull(persistence.channels.find(session.channelId))
        val transcript = persistence.transcripts.findBySession(sessionId)
        return RecordingPayload(
            id = sessionId.toString(),
            guildId = guild.discordId.toString(),
            channelId = channel.discordId.toString(),
            status = session.status.name,
            startedAt = session.startedAt?.toString(),
            endedAt = session.endedAt?.toString(),
            participantCount = persistence.participants.countUsersBySession(listOf(sessionId))[sessionId]?.toInt() ?: 0,
            durationSeconds = session.durationSeconds(),
            exports = persistence.exports.listBySession(sessionId).map { ExportPayload(it.id.toString(), it.format, it.bytes) },
            hasTranscript = transcript != null,
            hasSummary = persistence.summaries.findBySession(sessionId) != null,
        )
    }

    /** The session is already gone, so everything comes from the payload captured before deletion. */
    private fun deleted(sessionId: UUID, payload: Payload) = RecordingPayload(
        id = sessionId.toString(),
        guildId = payload.guildDiscordId.orEmpty(),
        channelId = payload.channelDiscordId.orEmpty(),
        status = "DELETED",
        startedAt = null,
        endedAt = payload.endedAt,
        participantCount = null,
        durationSeconds = null,
        exports = emptyList(),
        hasTranscript = false,
        hasSummary = false,
    )

    private fun RecordingSession.durationSeconds(): Long? {
        val start = startedAt ?: return null
        val end = endedAt ?: return null
        return Duration.between(start, end).seconds.coerceAtLeast(0)
    }

    private fun parse(job: Job): Payload = try {
        val payload = Json { ignoreUnknownKeys = true }.decodeFromJsonElement<Payload>(job.payload)
        val id = UUID.fromString(payload.sessionId)
        require(id.toString().equals(payload.sessionId, ignoreCase = true))
        require(job.sessionId == null || job.sessionId == id)
        require(payload.event in WebhookEvents.all)
        if (payload.event == WebhookEvents.RECORDING_DELETED) {
            require(payload.guildDiscordId != null && payload.channelDiscordId != null)
        }
        payload
    } catch (_: IllegalArgumentException) {
        throw InvalidJobPayloadException()
    }

    @Serializable
    private data class Payload(
        val sessionId: String,
        val event: String,
        val guildDiscordId: String? = null,
        val channelDiscordId: String? = null,
        val endedAt: String? = null,
    )

    companion object {
        fun idempotencyKey(event: String, sessionId: UUID) = "${JobTypes.SEND_WEBHOOK}:$event:$sessionId"

        fun completedPayload(sessionId: UUID): JsonObject = buildJsonObject {
            put("sessionId", sessionId.toString())
            put("event", WebhookEvents.RECORDING_COMPLETED)
        }
    }
}
