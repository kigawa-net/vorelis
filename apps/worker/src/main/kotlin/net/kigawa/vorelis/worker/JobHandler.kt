package net.kigawa.vorelis.worker

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import net.kigawa.vorelis.persistence.Job
import java.util.UUID

interface JobHandler {
    val type: String
    suspend fun handle(job: Job)
}

class InvalidJobPayloadException : Exception("Invalid job payload")

class RecordingSessionNotFoundException : Exception("Recording session not found")

// Per-track transcription jobs carry an extra trackId next to sessionId.
private val LenientJson = Json { ignoreUnknownKeys = true }

internal fun Job.recordingSessionId(): UUID = try {
    val value = LenientJson.decodeFromJsonElement<RecordingSessionPayload>(payload).sessionId
    UUID.fromString(value).also {
        require(it.toString().equals(value, ignoreCase = true))
        require(sessionId == null || sessionId == it)
    }
} catch (_: IllegalArgumentException) {
    throw InvalidJobPayloadException()
}

@Serializable
private data class RecordingSessionPayload(val sessionId: String)
