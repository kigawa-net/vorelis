package net.kigawa.vorelis.ffmpeg

import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.TimeUnit
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import net.kigawa.vorelis.audio.OpusPackToOgg

class FfmpegUnavailableException(cause: IOException) :
    IOException("FFmpeg was not found. Install ffmpeg and make it available on PATH to use --mux.", cause)

/**
 * The recording cannot be mixed on this worker (too long for memory, disk, or the WAV size limit).
 * Retrying will not help, so the job must fail permanently.
 */
class RecordingTooLongException(message: String) : Exception(message)

/**
 * The mixed result is shorter than the recorded session timeline, so part of the audio was lost
 * (e.g. gaps collapsed because the speaker timeline was not preserved).
 *
 * This is a permanent failure: retrying the same input produces the same truncated output. Failing
 * loudly is better than storing a mix that silently drops most of the meeting.
 */
class RecordingTruncatedException(message: String) : Exception(message)

object FfmpegMixer {
    /** これより大きいミックスはヒープではなくディスク（mmap）に置く。 */
    private const val SPILL_THRESHOLD_BYTES = 256L * 1024 * 1024

    /**
     * `maxEndMillis` はセグメントの終了時刻から求めるが、パケットの並び替えや重複で
     * 実際のデコード結果が数十ミリ秒だけ後ろに伸びることがある。バッファ上限のぎりぎりで
     * 失敗しないよう余裕を持たせる。
     */
    private const val MAX_END_MARGIN_MILLIS = 60_000L

    /**
     * ミックスの長さが録音の時間軸に対してこの割合を下回ったら、音声が欠落したとみなす。
     * 話者ごとの無音区間を詰めるとミックスだけが短くなる（2026-12-02 に 51 分 → 20 分）。
     */
    internal const val MIN_MIX_COVERAGE_PERCENT = 90

    /** samples counts stereo frames; clipped counts individual channel samples. */
    data class Result(val users: Int, val packets: Long, val samples: Long, val clipped: Long, val silent: Boolean)

    /**
     * Each entry in userPacks is one user's ordered list of OpusPack files.
     * [maxEndMillis] is the session-relative end of the last packet. When given, the PCM buffer is
     * allocated once; without it the buffer grows by doubling (peak ~1.5x and more GC churn).
     */
    @OptIn(ExperimentalPathApi::class)
    fun mix(
        userPacks: Iterable<Iterable<Path>>,
        output: Path,
        maxEndMillis: Long = 0,
        spillThresholdBytes: Long = SPILL_THRESHOLD_BYTES,
    ): Result {
        val users = userPacks.map { it.toList() }
        val destination = output.toAbsolutePath()
        if (Files.exists(destination)) {
            for (input in users.flatten()) {
                require(!Files.exists(input) || !Files.isSameFile(input, destination)) {
                    "Output must differ from OpusPack input: $input"
                }
            }
        }

        val temp = Files.createTempDirectory(destination.parent, ".vorelis-mix-")
        AutoCloseable { temp.deleteRecursively() }.use {
            val ogg = temp.resolve("user.ogg")
            val raw = temp.resolve("user.pcm")
            val stderr = temp.resolve("ffmpeg.stderr")
            val maxFrames = if (maxEndMillis > 0) {
                (maxEndMillis + MAX_END_MARGIN_MILLIS) * SAMPLE_RATE / 1000L
            } else {
                0L
            }
            val requiredBytes = if (maxFrames > 0) Math.multiplyExact(maxFrames, FRAME_BYTES.toLong()) else 0L
            // 長い録音はヒープに載せずディスクへ。OOM でワーカーごと落ちると他のジョブも巻き添えになる。
            val spillFile = if (requiredBytes > spillThresholdBytes) {
                // PCM と ffmpeg に渡す生 PCM で 2 倍のディスクを使う。
                val usable = Files.getFileStore(temp).usableSpace
                if (requiredBytes * 2 > usable) {
                    throw RecordingTooLongException(
                        "Recording is too long to mix (${maxEndMillis / 60_000} min, needs ${requiredBytes shr 20} MiB x2, available ${usable shr 20} MiB)",
                    )
                }
                temp.resolve("mix.pcm")
            } else {
                val budget = (Runtime.getRuntime().maxMemory() * 0.8).toLong()
                if (requiredBytes > budget) {
                    throw RecordingTooLongException(
                        "Recording is too long to mix in memory (${maxEndMillis / 60_000} min, needs ${requiredBytes shr 20} MiB, budget ${budget shr 20} MiB)",
                    )
                }
                null
            }
            val mixer = PcmMixer(maxFrames, spillFile)
            var packets = 0L
            for (packs in users) {
                // Keep each speaker on the session clock; otherwise a long pause collapses and
                // every speaker's audio is packed into the first few minutes.
                val track = OpusPackToOgg.convert(packs, ogg, preserveGaps = true)
                val startMillis = track.firstSessionMillis ?: continue
                packets += track.writtenRecords
                runFfmpeg(
                    listOf("-i", ogg.toString(), "-f", "f32le", "-acodec", "pcm_f32le",
                        "-ac", CHANNELS.toString(), "-ar", SAMPLE_RATE.toString(), "pipe:1"),
                    "decode", 600, stderr, ProcessBuilder.Redirect.to(raw.toFile()),
                )
                val startFrame = Math.multiplyExact(startMillis, SAMPLE_RATE / 1000L)
                addDecodedPcm(raw, startFrame, mixer)
            }

            // Encode one 20 ms silent packet's worth of PCM for a playable empty session.
            if (packets == 0L) mixer.add(0, FloatBuffer.allocate(SAMPLE_RATE / 50 * CHANNELS))
            val mixed = mixer.finish()
            // 話者ごとの無音区間を詰めてしまうと、ミックスの長さが録音の時間軸よりずっと短くなる。
            // 2026-12-02 の 51 分の録音が 20 分に縮んで保存された（残りは無音として消えた）。
            // 入力が同じなら再試行しても同じ結果なので、黙って短いミックスを保存せず恒久失敗にする。
            if (maxEndMillis > 0) {
                val mixedMillis = mixed.frames * 1000 / SAMPLE_RATE
                if (mixedMillis * 100 < maxEndMillis * MIN_MIX_COVERAGE_PERCENT) {
                    throw RecordingTruncatedException(
                        "Mix is shorter than the recording (mixed ${mixedMillis / 1000}s of ${maxEndMillis / 1000}s). " +
                            "Refusing to store audio that dropped part of the session.",
                    )
                }
            }
            val encoded = temp.resolve("mix.ogg")
            // WAV は 4 GiB までしか作れない。生の f32le を ffmpeg に渡して上限をなくす。
            // 直前のデコードで使った raw を作り直すので、追加のディスクは使わない。
            mixed.writeRaw(raw)
            runFfmpeg(
                listOf("-f", "f32le", "-acodec", "pcm_f32le",
                    "-ac", CHANNELS.toString(), "-ar", SAMPLE_RATE.toString(),
                    "-i", raw.toString(), "-c:a", "libopus", "-b:a", "96k", "-f", "ogg", encoded.toString()),
                "encode", 1800, stderr, ProcessBuilder.Redirect.DISCARD,
            )
            try {
                Files.move(encoded, destination, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(encoded, destination, REPLACE_EXISTING)
            }
            return Result(users.size, packets, mixed.frames, mixed.clipped, mixed.silent)
        }
    }

    private fun addDecodedPcm(path: Path, startFrame: Long, mixer: PcmMixer) {
        val bytes = ByteArray(64 * 1024)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var frame = startFrame
        Files.newInputStream(path).use { input ->
            while (true) {
                val count = input.readNBytes(bytes, 0, bytes.size)
                if (count == 0) break
                if (count % FRAME_BYTES != 0) throw IOException("FFmpeg returned an incomplete PCM frame")
                buffer.limit(count)
                mixer.add(frame, buffer.asFloatBuffer())
                frame += count / FRAME_BYTES
            }
        }
    }

    private fun runFfmpeg(
        arguments: List<String>,
        operation: String,
        timeoutSeconds: Long,
        stderr: Path,
        stdout: ProcessBuilder.Redirect,
    ) {
        // Both streams are drained directly to files or the null device, even during waitFor.
        val process = try {
            ProcessBuilder(listOf("ffmpeg", "-v", "error", "-nostdin") + arguments)
                .redirectOutput(stdout)
                .redirectError(stderr.toFile())
                .start()
        } catch (failure: IOException) {
            // ProcessBuilder wraps the native ENOENT code, with wording that varies by JDK.
            val launchError = failure.cause?.message.orEmpty()
            if (launchError.startsWith("error=2,") || launchError.startsWith("Exec failed, error: 2 ")) {
                throw FfmpegUnavailableException(failure)
            }
            throw failure
        }

        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly().onExit().join()
                throw ffmpegFailure(operation, "timed out after ${timeoutSeconds}s", process.exitValue(), stderr)
            }
            if (process.exitValue() != 0) {
                throw ffmpegFailure(operation, "failed", process.exitValue(), stderr)
            }
        } finally {
            if (process.isAlive) process.destroyForcibly().onExit().join()
            process.outputStream.close()
        }
    }

    private fun ffmpegFailure(operation: String, reason: String, exitCode: Int, stderr: Path): IOException {
        val tail = RandomAccessFile(stderr.toFile(), "r").use { file ->
            val size = minOf(file.length(), 2048L).toInt()
            file.seek(file.length() - size)
            ByteArray(size).also { file.readFully(it) }.decodeToString().trimEnd()
        }
        return IOException("FFmpeg $operation $reason (exit code $exitCode)\n$tail")
    }
}
