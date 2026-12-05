package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import net.kigawa.vorelis.audio.OpusPackToOgg
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.TranscriptSegment
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.transcription.Transcriber
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * 録音中のセグメントを 1 件ずつ転写し、暫定の文字起こしを蓄積する。
 * 完了後の TRANSCRIBE_AUDIO が全体を上書きするため、ここは上書き可能な暫定結果として扱う。
 */
@OptIn(ExperimentalPathApi::class)
class TranscribeSegmentHandler(
    private val persistence: MariaDbPersistence,
    private val storage: S3SegmentStorage,
    private val transcriber: Transcriber,
    private val model: String,
    private val language: String? = null,
    private val summaryLiveEnabled: Boolean = false,
) : JobHandler {
    override val type = JobTypes.TRANSCRIBE_SEGMENT

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val payload = try {
            // UPLOAD_SEGMENT と同じ payload（sessionId 付き）が届く。未知キーで失敗させない。
            LenientJson.decodeFromJsonElement<Payload>(job.payload)
        } catch (_: IllegalArgumentException) {
            throw InvalidJobPayloadException()
        }
        val key = try {
            ObjectKey.parse(payload.objectKey)
        } catch (_: IllegalArgumentException) {
            throw InvalidJobPayloadException()
        }
        val trackId = try {
            UUID.fromString(payload.trackId)
        } catch (_: IllegalArgumentException) {
            throw InvalidJobPayloadException()
        }
        require(payload.startMillis >= 0 && payload.endMillis >= payload.startMillis && payload.packetCount >= 0) {
            "Invalid live transcription payload"
        }
        val sessionId = key.sessionId
        val session = persistence.sessions.find(sessionId) ?: throw RecordingSessionNotFoundException()
        // 完了後は全体転写が上書きするので、暫定ジョブは冪等にスキップする。
        if (session.status == RecordingStatus.COMPLETED || session.status == RecordingStatus.FAILED) return@withContext
        val track = persistence.tracks.find(trackId) ?: throw InvalidJobPayloadException()
        if (track.sessionId != sessionId || track.userId != key.userId) throw InvalidJobPayloadException()

        val temp = Files.createTempDirectory("vorelis-stt-live-")
        try {
            val pack = temp.resolve("segment.opuspack")
            Files.write(pack, storage.get(key))
            coroutineContext.ensureActive()
            val ogg = temp.resolve("segment.ogg")
            val written = runInterruptible { OpusPackToOgg.convert(listOf(pack), ogg).writtenRecords }
            if (written == 0) {
                logger.debug("Live segment {} has no audio packets; skipping STT", key)
                return@withContext
            }
            val result = transcriber.transcribe(Files.readAllBytes(ogg), "live.ogg", language)
            coroutineContext.ensureActive()
            val segments = result.segments.map {
                TranscriptSegment(
                    it.startMillis + payload.startMillis, it.endMillis + payload.startMillis,
                    it.text, track.userId,
                )
            }
            if (segments.isEmpty() && result.text.isBlank()) {
                logger.debug("Live segment {} returned no text; skipping save", key)
                return@withContext
            }
            persistence.saveLiveSegment(
                sessionId, track.userId, payload.startMillis, payload.endMillis,
                result.language ?: language, model, segments, summaryLiveEnabled, key.segment.toLong(),
            )
        } finally {
            temp.deleteRecursively()
        }
    }

    @Serializable
    private data class Payload(
        val objectKey: String,
        val trackId: String,
        val startMillis: Long,
        val endMillis: Long,
        val packetCount: Long,
    )

    private companion object {
        val logger = LoggerFactory.getLogger(TranscribeSegmentHandler::class.java)
        // UPLOAD_SEGMENT が入れる sessionId など、Payload に無いキーを無視する。
        val LenientJson = Json { ignoreUnknownKeys = true }
    }
}
