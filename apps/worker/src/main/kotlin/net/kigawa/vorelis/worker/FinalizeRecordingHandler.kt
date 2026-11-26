package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobQueue
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingSessionRepository
import net.kigawa.vorelis.persistence.RecordingStatus.COMPLETED
import net.kigawa.vorelis.persistence.RecordingStatus.FINALIZING
import net.kigawa.vorelis.persistence.RecordingStatus.PROCESSING
import java.util.UUID

private class OutstandingSegmentUploadsException : Exception()

class FinalizeRecordingHandler internal constructor(
    private val findSession: (UUID) -> RecordingSession?,
    private val transitionToProcessing: (UUID) -> Boolean,
    private val enqueueMix: (UUID, JsonElement) -> Unit,
    private val hasOutstandingUploads: (UUID) -> Boolean = { false },
) : JobHandler {
    constructor(sessions: RecordingSessionRepository, queue: JobQueue) : this(
        sessions::find,
        { sessions.transition(it, FINALIZING, PROCESSING) },
        { id, payload -> queue.enqueue(JobTypes.MIX_AUDIO, payload, "${JobTypes.MIX_AUDIO}:$id", sessionId = id) },
        { queue.hasOutstanding(it, JobTypes.UPLOAD_SEGMENT) },
    )

    override val type = JobTypes.FINALIZE_RECORDING

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val id = job.recordingSessionId()
        if (hasOutstandingUploads(id)) throw OutstandingSegmentUploadsException()
        var status = (findSession(id) ?: throw RecordingSessionNotFoundException()).status
        if (status == FINALIZING) {
            status = if (transitionToProcessing(id)) PROCESSING
            else (findSession(id) ?: throw RecordingSessionNotFoundException()).status
        }
        if (status == COMPLETED) return@withContext
        check(status == PROCESSING) { "Recording session is not ready to finalize" }

        // Repair a retry after the transition committed but before the mix job was queued.
        ensureActive()
        enqueueMix(id, job.payload)
    }
}
