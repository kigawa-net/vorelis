package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.TranscriptSegment
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.transcription.Transcriber

class TranscribeAudioHandler(
    private val persistence: MariaDbPersistence,
    private val storage: S3SegmentStorage,
    private val transcriber: Transcriber,
    private val model: String,
    private val language: String? = null,
    private val summaryEnabled: Boolean = false,
) : JobHandler {
    override val type = JobTypes.TRANSCRIBE_AUDIO

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val sessionId = job.recordingSessionId()
        val session = persistence.sessions.find(sessionId) ?: throw RecordingSessionNotFoundException()
        check(session.status == RecordingStatus.COMPLETED) { "Recording session is not ready to transcribe" }

        val key = persistence.exports.listBySession(sessionId).asSequence()
            .filter { it.format == "ogg" && it.trackId == null && it.objectKey.endsWith("/mixed.ogg") }
            .mapNotNull {
                try {
                    ExportKey.parse(it.objectKey)
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            .firstOrNull { it.sessionId == sessionId && it.path == "mixed.ogg" }
            ?: error("Mixed audio export is missing")

        val result = transcriber.transcribe(storage.get(key), key.path, language)
        ensureActive()
        persistence.saveTranscript(
            sessionId, result.language ?: language, model, result.text, result.durationSeconds,
            result.segments.map { TranscriptSegment(it.startMillis, it.endMillis, it.text) },
            summaryEnabled,
        )
    }
}
