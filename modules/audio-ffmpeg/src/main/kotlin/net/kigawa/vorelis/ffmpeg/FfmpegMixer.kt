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

/** The recording is too long to mix in memory. Retrying will not help, so the job must fail permanently. */
class RecordingTooLongException(maxEndMillis: Long, requiredBytes: Long, budgetBytes: Long) :
    Exception("Recording is too long to mix in memory (${maxEndMillis / 60_000} min, needs ${requiredBytes shr 20} MiB, budget ${budgetBytes shr 20} MiB)")

object FfmpegMixer {
    /** samples counts stereo frames; clipped counts individual channel samples. */
    data class Result(val users: Int, val packets: Long, val samples: Long, val clipped: Long, val silent: Boolean)

    /**
     * Each entry in userPacks is one user's ordered list of OpusPack files.
     * [maxEndMillis] is the session-relative end of the last packet. When given, the PCM buffer is
     * allocated once; without it the buffer grows by doubling (peak ~1.5x and more GC churn).
     */
    @OptIn(ExperimentalPathApi::class)
    fun mix(userPacks: Iterable<Iterable<Path>>, output: Path, maxEndMillis: Long = 0): Result {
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
            val maxFrames = if (maxEndMillis > 0) maxEndMillis * SAMPLE_RATE / 1000L else 0L
            // OOM でワーカーごと落ちると他のジョブも巻き添えになる。先に見積もって恒久失敗にする。
            if (maxFrames > 0) {
                val required = Math.multiplyExact(maxFrames, FRAME_BYTES.toLong())
                val budget = (Runtime.getRuntime().maxMemory() * 0.8).toLong()
                if (required > budget) throw RecordingTooLongException(maxEndMillis, required, budget)
            }
            val mixer = PcmMixer(maxFrames)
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
                    "decode", 120, stderr, ProcessBuilder.Redirect.to(raw.toFile()),
                )
                val startFrame = Math.multiplyExact(startMillis, SAMPLE_RATE / 1000L)
                addDecodedPcm(raw, startFrame, mixer)
            }

            // Encode one 20 ms silent packet's worth of PCM for a playable empty session.
            if (packets == 0L) mixer.add(0, FloatBuffer.allocate(SAMPLE_RATE / 50 * CHANNELS))
            val mixed = mixer.finish()
            val wave = temp.resolve("mix.wav")
            val encoded = temp.resolve("mix.ogg")
            mixed.writeWave(wave)
            runFfmpeg(
                listOf("-i", wave.toString(), "-c:a", "libopus", "-b:a", "96k", "-f", "ogg", encoded.toString()),
                "encode", 300, stderr, ProcessBuilder.Redirect.DISCARD,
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
