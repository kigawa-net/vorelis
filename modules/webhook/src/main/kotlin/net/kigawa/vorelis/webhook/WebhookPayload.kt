package net.kigawa.vorelis.webhook

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

object WebhookEvents {
    const val RECORDING_COMPLETED = "recording.completed"
    const val RECORDING_DELETED = "recording.deleted"
    val all = setOf(RECORDING_COMPLETED, RECORDING_DELETED)
}

@Serializable
data class WebhookPayload(
    val event: String,
    val deliveryId: String,
    val sentAt: String,
    val recording: RecordingPayload,
) {
    fun toJson(): String = json.encodeToString(serializer(), this)

    private companion object {
        val json = Json { encodeDefaults = true; explicitNulls = true }
    }
}

/** Counts and metadata only: never audio, transcript text, or user IDs. */
@Serializable
data class RecordingPayload(
    val id: String,
    val guildId: String,
    val channelId: String,
    val status: String,
    val startedAt: String?,
    val endedAt: String?,
    val participantCount: Int?,
    val durationSeconds: Long?,
    val exports: List<ExportPayload>,
    val hasTranscript: Boolean,
    val hasSummary: Boolean,
)

@Serializable
data class ExportPayload(val id: String, val format: String, val bytes: Long)
