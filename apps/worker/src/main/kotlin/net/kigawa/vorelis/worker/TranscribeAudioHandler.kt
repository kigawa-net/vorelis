package net.kigawa.vorelis.worker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.vorelis.audio.OpusPackToOgg
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.TranscriptSegment
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.transcription.Transcriber
import net.kigawa.vorelis.transcription.TranscriptionResult
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

@OptIn(ExperimentalPathApi::class)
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

        val trackId = job.trackIdOrNull()
        if (trackId != null) {
            transcribeTrack(sessionId, trackId)
            return@withContext
        }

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

        val result = transcribeAudio(storage.get(key), key.path)
        ensureActive()
        persistence.saveTranscript(
            sessionId, result.language ?: language, model, result.text, result.durationSeconds,
            result.segments.map { TranscriptSegment(it.startMillis, it.endMillis, it.text) },
            summaryEnabled,
        )
    }

    /**
     * 長い音声は分割して送る。1 リクエストが長いと Whisper が同じ語を繰り返すことがあり、
     * 分割するとループの影響を 1 チャンクに閉じ込められる。
     */
    private suspend fun transcribeAudio(audio: ByteArray, filename: String): TranscriptionResult {
        val temp = Files.createTempDirectory("vorelis-stt-chunks-")
        try {
            val input = temp.resolve("input.ogg")
            Files.write(input, audio)
            val chunks = try {
                runInterruptible { AudioChunker.split(input, temp.resolve("chunks")) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn(
                    "Could not split audio for chunked transcription; falling back to one request ({})",
                    failure.javaClass.simpleName,
                )
                return transcriber.transcribe(audio, filename, language)
            }
            if (chunks.size <= 1) return transcriber.transcribe(audio, filename, language)

            logger.info("Transcribing {} in {} chunks", filename, chunks.size)
            val results = chunks.map { chunk -> transcribeChunk(temp, chunk) }
            return mergeChunkResults(chunks, results)
        } finally {
            temp.deleteRecursively()
        }
    }

    /**
     * 1 チャンクを転写する。結果がチャンクの後半まで届いていなければ、Whisper が途中で
     * ループして打ち切られたとみなし、30 秒単位に分割し直して取りこぼしを減らす。
     */
    private suspend fun transcribeChunk(workspace: Path, chunk: AudioChunk): TranscriptionResult {
        coroutineContext.ensureActive()
        val result = transcriber.transcribe(
            Files.readAllBytes(chunk.file), chunk.file.fileName.toString(), language,
        )
        val lastEndMillis = result.segments.maxOfOrNull { it.endMillis } ?: 0L
        if (coversChunk(chunk, result) || chunk.durationMillis <= RETRY_MIN_CHUNK_MILLIS) return result

        logger.warn(
            "Transcription of {} stopped at {} of {} ms; retrying in {}-second chunks",
            chunk.file.fileName, lastEndMillis, chunk.durationMillis, RETRY_CHUNK_SECONDS,
        )
        val subChunks = try {
            runInterruptible {
                AudioChunker.split(chunk.file, workspace.resolve("retry-${chunk.file.fileName}"), RETRY_CHUNK_SECONDS)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(
                "Could not split {} again; keeping the partial result ({})",
                chunk.file.fileName, failure.javaClass.simpleName,
            )
            return result
        }
        if (subChunks.size <= 1) return result

        val absolute = subChunks.map {
            AudioChunk(chunk.startMillis + it.startMillis, it.durationMillis, it.file)
        }
        val subResults = subChunks.map { sub ->
            coroutineContext.ensureActive()
            transcriber.transcribe(Files.readAllBytes(sub.file), sub.file.fileName.toString(), language)
        }
        return mergeChunkResults(absolute, subResults)
    }

    private suspend fun transcribeTrack(sessionId: UUID, trackId: UUID) {
        val tracks = persistence.tracks.listBySession(sessionId)
        val track = tracks.firstOrNull { it.id == trackId }
        if (track == null) {
            logger.warn("Track {} of session {} not found; skipping transcription", trackId, sessionId)
            return
        }
        val speakers = tracks.map { it.userId }.distinct().size
        // All tracks of one speaker are merged into a single recording (a speaker may reconnect with a new SSRC).
        val segments = persistence.segments.listBySession(sessionId).filter { it.userId == track.userId }
            .sortedWith(compareBy({ it.startMillis }, { it.seqNo }))
        if (segments.isEmpty()) {
            logger.warn("Track {} of session {} has no segments; skipping transcription", trackId, sessionId)
            return
        }
        val offset = segments.first().startMillis

        val temp = Files.createTempDirectory("vorelis-stt-track-")
        try {
            val packs = segments.mapIndexed { index, segment ->
                coroutineContext.ensureActive()
                Files.write(temp.resolve("$index.opuspack"), storage.get(ObjectKey.parse(segment.objectKey)))
            }
            val ogg = temp.resolve("track.ogg")
            val written = runInterruptible { OpusPackToOgg.convert(packs, ogg, preserveGaps = true).writtenRecords }
            if (written == 0) {
                logger.warn("Track {} of session {} has no audio packets; skipping transcription", trackId, sessionId)
                return
            }
            val result = transcribeAudio(Files.readAllBytes(ogg), "track.ogg")
            coroutineContext.ensureActive()
            val completed = persistence.saveTrackTranscript(
                sessionId, track.userId, result.language ?: language, model,
                result.segments.map {
                    TranscriptSegment(it.startMillis + offset, it.endMillis + offset, it.text, track.userId)
                },
                speakers, summaryEnabled,
            )
            logger.info("Transcribed track {} of session {} (segments={}, completed={})", trackId, sessionId, result.segments.size, completed)
        } finally {
            temp.deleteRecursively()
        }
    }

    private companion object {
        val logger = LoggerFactory.getLogger(TranscribeAudioHandler::class.java)

        /** 取りこぼしを再分割するときのチャンク長。Whisper の 30 秒ウィンドウに合わせる。 */
        const val RETRY_CHUNK_SECONDS = 30L

        /** これ以下の長さのチャンクは再分割しても改善しないので、そのまま採用する。 */
        const val RETRY_MIN_CHUNK_MILLIS = 60_000L
    }
}

private fun Job.trackIdOrNull(): UUID? = try {
    (payload as? JsonObject)?.get("trackId")?.jsonPrimitive?.content?.let(UUID::fromString)
} catch (_: IllegalArgumentException) {
    throw InvalidJobPayloadException()
}
