package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.summarization.ChatLog
import net.kigawa.vorelis.summarization.SummaryGenerator
import net.kigawa.vorelis.transcription.TranscriptionSegment

class GenerateSummaryHandler(
    private val persistence: MariaDbPersistence,
    private val generator: SummaryGenerator,
) : JobHandler {
    override val type = JobTypes.GENERATE_SUMMARY

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val sessionId = job.recordingSessionId()
        val transcript = persistence.transcripts.findBySession(sessionId) ?: error("Transcript is missing")
        val chats = runCatching { persistence.chatMessages.listBySession(sessionId) }.getOrDefault(emptyList())
        val result = generator.generate(
            transcript.text.orEmpty(),
            transcript.segments.map { TranscriptionSegment(it.startMillis, it.endMillis, it.text) },
            chats.map { ChatLog(it.offsetMillis, it.displayName ?: "ユーザー ${it.userId}", it.text) },
        )
        ensureActive()
        persistence.summaries.upsert(transcript.id, result.markdown, result.model)
    }
}
