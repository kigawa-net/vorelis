package net.kigawa.vorelis.api

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingStatus
import java.util.UUID

/** Statuses whose post-processing an operator may push forward again. */
private val requeueableStatuses = setOf(
    RecordingStatus.FINALIZING, RecordingStatus.PROCESSING, RecordingStatus.COMPLETED,
)

/**
 * Puts a stalled or failed post-processing job back on the queue. Returns the job types that were
 * queued, or an empty list when there is nothing to requeue (still running, nothing failed, or a
 * state the worker cannot make progress from) — the caller turns that into a 409.
 */
internal fun interface RecordingRequeue {
    fun request(sessionId: UUID, status: RecordingStatus, existing: List<Job>): List<String>

    companion object {
        val Unconfigured = RecordingRequeue { _, _, _ -> error("Recording requeue is not configured") }
    }
}

internal class JobRecordingRequeue(private val jobs: JobQueue) : RecordingRequeue {
    override fun request(sessionId: UUID, status: RecordingStatus, existing: List<Job>): List<String> {
        if (status !in requeueableStatuses) return emptyList()
        // Something is already running: requeueing would only duplicate work the worker owns.
        if (existing.any { it.status == JobStatus.PENDING || it.status == JobStatus.RUNNING }) return emptyList()

        val failed = existing.filter { it.status == JobStatus.FAILED }
        if (failed.isNotEmpty()) {
            // reviveFailed puts a permanently failed job back as PENDING with its attempts reset.
            failed.forEach {
                jobs.enqueue(it.type, it.payload, it.idempotencyKey, sessionId = sessionId, reviveFailed = true)
            }
            return failed.map { it.type }.distinct()
        }

        // Nothing failed and nothing is running: the session is stuck before its next stage started.
        val type = when (status) {
            RecordingStatus.FINALIZING -> JobTypes.FINALIZE_RECORDING
            RecordingStatus.PROCESSING -> JobTypes.MIX_AUDIO
            else -> return emptyList()
        }
        if (existing.any { it.type == type }) return emptyList()
        jobs.enqueue(
            type,
            buildJsonObject { put("sessionId", sessionId.toString()) },
            "$type:$sessionId",
            sessionId = sessionId,
            reviveFailed = true,
        )
        return listOf(type)
    }
}
