package net.kigawa.vorelis.api

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.JobQueue
import net.kigawa.vorelis.persistence.JobTypes
import java.util.UUID

/** Queues asynchronous removal of a recording; the worker performs the actual deletion. */
internal fun interface RecordingDeletionQueue {
    fun request(sessionId: UUID)

    companion object {
        val Unconfigured = RecordingDeletionQueue { error("Recording deletion queue is not configured") }
    }
}

internal class JobRecordingDeletionQueue(private val jobs: JobQueue) : RecordingDeletionQueue {
    override fun request(sessionId: UUID) {
        jobs.enqueue(
            JobTypes.DELETE_RECORDING,
            buildJsonObject {
                put("sessionId", sessionId.toString())
                put("source", "api")
            },
            JobTypes.deleteRecordingKey(sessionId),
            sessionId = sessionId,
            reviveFailed = true,
        )
    }
}
