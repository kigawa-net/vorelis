package net.kigawa.vorelis.worker

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runInterruptible
import net.kigawa.vorelis.transcription.TranscriptionResult
import net.kigawa.vorelis.transcription.TranscriptionSegment
import org.slf4j.LoggerFactory

internal data class AudioChunk(val startMillis: Long, val durationMillis: Long, val file: Path)

internal fun mergeChunkResults(
    chunks: List<AudioChunk>,
    results: List<TranscriptionResult>,
): TranscriptionResult {
    require(chunks.size == results.size)
    val segments = mutableListOf<TranscriptionSegment>()
    val texts = mutableListOf<String>()
    var language: String? = null
    var endMillis = 0L
    for ((chunk, result) in chunks.zip(results)) {
        language = language ?: result.language
        if (result.text.isNotBlank()) texts += result.text
        result.segments.forEach {
            segments += TranscriptionSegment(it.startMillis + chunk.startMillis, it.endMillis + chunk.startMillis, it.text)
        }
        endMillis = maxOf(endMillis, chunk.startMillis + chunk.durationMillis)
    }
    return TranscriptionResult(texts.joinToString(" "), language, endMillis / 1000.0, segments)
}

/** 転写結果がチャンク全体のこの割合に届かなければ、途中でループして打ち切られた疑いがある。 */
internal const val MIN_COVERAGE_PERCENT = 50

/** 取りこぼしを再分割するときのチャンク長。Whisper の 30 秒ウィンドウに合わせる。 */
internal const val RETRY_CHUNK_SECONDS = 30L

/** これ以下の長さのチャンクは再分割しても改善しないので、そのまま採用する。 */
internal const val RETRY_MIN_CHUNK_MILLIS = 60_000L

internal fun coversChunk(chunk: AudioChunk, result: TranscriptionResult): Boolean {
    if (chunk.durationMillis <= 0) return true
    val lastEndMillis = result.segments.maxOfOrNull { it.endMillis } ?: 0L
    return lastEndMillis * 100 >= chunk.durationMillis * MIN_COVERAGE_PERCENT
}

/**
 * 1 チャンクを転写する。結果がチャンクの後半まで届いていなければ、Whisper が途中で
 * ループして打ち切られたとみなし、30 秒単位に分割し直して取りこぼしを減らす。
 *
 * 返すセグメントの時刻は親チャンクの先頭を 0 とした相対値。呼び出し側が
 * [mergeChunkResults] に渡すときに一度だけチャンクのオフセットを足す。
 * ここで親のオフセットを足すと、外側の結合で二重に加算されるので足さない。
 */
internal suspend fun transcribeChunkWithRetry(
    chunk: AudioChunk,
    workspace: Path,
    transcribe: suspend (AudioChunk) -> TranscriptionResult,
): TranscriptionResult {
    val result = transcribe(chunk)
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
    return mergeChunkResults(subChunks, subChunks.map { transcribe(it) })
}

private val logger = LoggerFactory.getLogger("net.kigawa.vorelis.worker.AudioChunker")

/**
 * 長い音声を固定長に分割する。
 *
 * Whisper は長い音声で同じ語を延々と繰り返すことがある。リクエストを分けると、
 * ループが起きても 1 チャンクだけに閉じ込められ、次のチャンクは新しい状態で始まる。
 */
internal object AudioChunker {
    fun split(input: Path, outputDir: Path, chunkSeconds: Long = DEFAULT_CHUNK_SECONDS): List<AudioChunk> {
        require(chunkSeconds > 0)
        Files.createDirectories(outputDir)
        val pattern = outputDir.resolve("chunk-%05d.ogg")
        val process = ProcessBuilder(
            "ffmpeg", "-v", "error", "-nostdin", "-i", input.toString(),
            "-f", "segment", "-segment_time", chunkSeconds.toString(),
            "-reset_timestamps", "1", "-c", "copy", pattern.toString(),
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        try {
            if (!process.waitFor(300, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("ffmpeg split timed out")
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        if (process.exitValue() != 0) throw IOException("ffmpeg split failed: $output")

        val files = Files.list(outputDir).use { it.sorted().toList() }
        var startMillis = 0L
        return files.map { file ->
            val durationMillis = probeDurationMillis(file)
            AudioChunk(startMillis, durationMillis, file).also { startMillis += durationMillis }
        }
    }

    private fun probeDurationMillis(file: Path): Long {
        val process = ProcessBuilder(
            "ffprobe", "-v", "error", "-show_entries", "format=duration",
            "-of", "default=noprint_wrappers=1:nokey=1", file.toString(),
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("ffprobe timed out for $file")
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
        if (process.exitValue() != 0) throw IOException("ffprobe failed for $file: $output")
        return output.trim().toDoubleOrNull()?.times(1000)?.roundToLong()
            ?: throw IOException("ffprobe returned an invalid duration for $file: $output")
    }

    const val DEFAULT_CHUNK_SECONDS = 120L
}
