package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.webhook.WebhookEvents
import java.util.UUID

/**
 * Deletes a recording's stored audio, then its database rows, then records an audit entry.
 * S3 goes first: if it fails the rows remain and the job is retried; a retry after a partial run is safe
 * because S3 deletes are idempotent and an already-deleted session is a successful no-op.
 */
class DeleteRecordingHandler(
    private val spool: LocalSpool,
    private val storage: S3SegmentStorage,
    private val persistence: MariaDbPersistence,
    private val webhookEnabled: Boolean = false,
) : JobHandler {
    override val type = JobTypes.DELETE_RECORDING

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val (sessionId, source) = parse(job)
        spool.list().filter { it.key.sessionId == sessionId }.forEach { spool.delete(it.key) }
        ensureActive()

        val targets = persistence.recordingDeletions.findTargets(sessionId) ?: return@withContext
        // Before anything is removed: afterwards the guild, channel and end time can no longer be read.
        if (webhookEnabled) enqueueDeletedWebhook(sessionId)
        for (raw in targets.segmentObjectKeys) storage.delete(ObjectKey.parse(raw))
        for (raw in targets.exportObjectKeys) storage.delete(ExportKey.parse(raw))
        ensureActive()

        val deleted = persistence.recordingDeletions.deleteSession(sessionId) ?: return@withContext
        persistence.auditLogs.record(deleted.guildId, null, AUDIT_ACTION, buildJsonObject {
            put("sessionId", sessionId.toString())
            put("segments", deleted.segments)
            put("exports", deleted.exports)
            put("source", source)
        })
    }

    private fun enqueueDeletedWebhook(sessionId: UUID) {
        val session = persistence.sessions.find(sessionId) ?: return
        val guild = checkNotNull(persistence.guilds.find(session.guildId))
        val channel = checkNotNull(persistence.channels.find(session.channelId))
        persistence.jobs.enqueue(
            JobTypes.SEND_WEBHOOK,
            buildJsonObject {
                put("sessionId", sessionId.toString())
                put("event", WebhookEvents.RECORDING_DELETED)
                put("guildDiscordId", guild.discordId.toString())
                put("channelDiscordId", channel.discordId.toString())
                session.endedAt?.let { put("endedAt", it.toString()) }
            },
            SendWebhookHandler.idempotencyKey(WebhookEvents.RECORDING_DELETED, sessionId),
            sessionId = null, // the session row is about to be deleted
        )
    }

    private fun parse(job: Job): Pair<UUID, String> = try {
        val payload = Json.decodeFromJsonElement<Payload>(job.payload)
        val sessionId = UUID.fromString(payload.sessionId)
        require(sessionId.toString().equals(payload.sessionId, ignoreCase = true))
        require(job.sessionId == null || job.sessionId == sessionId)
        val source = payload.source ?: SOURCE_API
        require(source == SOURCE_API || source == SOURCE_RETENTION)
        sessionId to source
    } catch (_: IllegalArgumentException) {
        throw InvalidJobPayloadException()
    }

    @Serializable
    private data class Payload(val sessionId: String, val source: String? = null)

    companion object {
        const val AUDIT_ACTION = "recording.delete"
        const val SOURCE_API = "api"
        const val SOURCE_RETENTION = "retention"
    }
}
