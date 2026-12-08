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
            val results = chunks.map { chunk ->
                coroutineContext.ensureActive()
                transcribeChunkWithRetry(chunk, temp) { target ->
                    coroutineContext.ensureActive()
                    transcriber.transcribe(
                        Files.readAllBytes(target.file), target.file.fileName.toString(), language,
                    )
                }
            }
            return mergeChunkResults(chunks, results)
        } finally {
            temp.deleteRecursively()
        }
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

        val temp = Files.createTempDirectory("vorelis-stt-track-")
        try {
            val packs = segments.mapIndexed { index, segment ->
                coroutineContext.ensureActive()
                Files.write(temp.resolve("$index.opuspack"), storage.get(ObjectKey.parse(segment.objectKey)))
            }
            val ogg = temp.resolve("track.ogg")
            // 話者の発話だけを詰めた密な音声にする。無音の多いままだとチャンク転写で
            // 後半が打ち切られ、取りこぼしになる（2026-12-07 実測: mixed 78.6% に対し
            // per-track 65.8%）。密な音声の時刻は denseToSessionMillis で戻す。
            val conversion = runInterruptible { OpusPackToOgg.convert(packs, ogg) }
            if (conversion.writtenRecords == 0) {
                logger.warn("Track {} of session {} has no audio packets; skipping transcription", trackId, sessionId)
                return
            }
            val result = transcribeAudio(Files.readAllBytes(ogg), "track.ogg")
            coroutineContext.ensureActive()
            val denseTimeline = conversion.denseToSessionMillis
            val completed = persistence.saveTrackTranscript(
                sessionId, track.userId, result.language ?: language, model,
                result.segments.map {
                    TranscriptSegment(denseToSession(it.startMillis, denseTimeline), denseToSession(it.endMillis, denseTimeline), it.text, track.userId)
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
    }
}

private fun Job.trackIdOrNull(): UUID? = try {
    (payload as? JsonObject)?.get("trackId")?.jsonPrimitive?.content?.let(UUID::fromString)
} catch (_: IllegalArgumentException) {
    throw InvalidJobPayloadException()
}

/**
 * 密なトラック音声の時刻をセッション時刻へ戻す。[mapping] は出力の i 番目の
 * 20 ms フレームに対応するセッション時刻。空のときはフォールバックで 0 始まりとみなす。
 */
internal fun denseToSession(denseMillis: Long, mapping: List<Long>): Long {
    if (mapping.isEmpty()) return denseMillis
    val clamped = denseMillis.coerceAtLeast(0)
    val index = (clamped / 20).coerceIn(0L, (mapping.size - 1).toLong()).toInt()
    return mapping[index] + (clamped % 20)
}
