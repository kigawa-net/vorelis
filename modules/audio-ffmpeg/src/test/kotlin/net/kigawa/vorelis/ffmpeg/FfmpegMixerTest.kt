package net.kigawa.vorelis.ffmpeg

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import net.kigawa.vorelis.audio.OpusPackWriter
import net.kigawa.vorelis.audio.RecordedPacket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class FfmpegMixerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `mixes overlapping tones on the session timeline`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val first = writeTonePack(1, 440, 0)
        val second = writeTonePack(2, 880, 500)
        val output = directory.resolve("mixed.ogg")

        val result = FfmpegMixer.mix(listOf(listOf(first), listOf(second)), output)
        assertEquals(FfmpegMixer.Result(2, 100, 72_000, 0, false), result)

        val metadata = runCommand(
            "ffprobe", "-v", "error", "-select_streams", "a:0",
            "-show_entries", "stream=codec_name,duration", "-of", "default=noprint_wrappers=1", output.toString(),
        ).decodeToString().lineSequence().filter { '=' in it }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("opus", metadata["codec_name"])
        val duration = metadata.getValue("duration").toDouble()
        assertEquals(1.5, duration, 0.025)

        val bytes = runCommand(
            "ffmpeg", "-v", "error", "-i", output.toString(), "-f", "f32le",
            "-acodec", "pcm_f32le", "-ac", "2", "-ar", "48000", "pipe:1",
        )
        assertEquals(72_000 * FRAME_BYTES, bytes.size)
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val left = FloatArray(bytes.size / FRAME_BYTES) { pcm.get(it * CHANNELS) }
        val overlap440 = energy(left, 440, 600)
        val overlap880 = energy(left, 880, 600)
        val offFrequency = energy(left, 600, 600)
        val beforeOverlap = energy(left, 440, 200) / energy(left, 880, 200)
        val afterOverlap = energy(left, 880, 1100) / energy(left, 440, 1100)
        println(
            "codec_name=opus duration=$duration s decodedFrames=${left.size} " +
                "overlap440/600=${overlap440 / offFrequency} overlap880/600=${overlap880 / offFrequency} " +
                "before440/880=$beforeOverlap after880/440=$afterOverlap",
        )
        assertTrue(overlap440 > 100 * offFrequency && overlap880 > 100 * offFrequency)
        assertTrue(beforeOverlap > 100 && afterOverlap > 100)
    }

    @Test
    fun `keeps one speaker's later segment on the session timeline`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val first = writeTonePack(1, 440, 0, "first")
        val second = writeTonePack(1, 880, 5_000, "second")
        val output = directory.resolve("gapped.ogg")

        val result = FfmpegMixer.mix(listOf(listOf(first, second)), output)
        assertEquals(FfmpegMixer.Result(1, 100L, 6L * SAMPLE_RATE, 0L, false), result)

        val bytes = runCommand(
            "ffmpeg", "-v", "error", "-i", output.toString(), "-f", "f32le",
            "-acodec", "pcm_f32le", "-ac", "2", "-ar", "48000", "pipe:1",
        )
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val left = FloatArray(bytes.size / FRAME_BYTES) { pcm.get(it * CHANNELS) }
        assertEquals(6 * SAMPLE_RATE, left.size)
        val firstTone = energy(left, 440, 200)
        val secondTone = energy(left, 880, 5_200)
        val earlierSecondTone = energy(left, 880, 1_200)
        val gap = energy(left, 600, 2_500)
        assertTrue(firstTone > 100 * gap)
        assertTrue(secondTone > 100 * gap)
        assertTrue(earlierSecondTone < secondTone / 100)
    }

    private fun writeTonePack(userId: Long, frequency: Int, startMillis: Long, tag: String = userId.toString()): Path {
        val ogg = directory.resolve("$tag.ogg")
        runCommand(
            "ffmpeg", "-v", "error", "-f", "lavfi",
            "-i", "sine=frequency=$frequency:sample_rate=48000:duration=1",
            "-c:a", "libopus", "-frame_duration", "20", ogg.toString(),
        )
        // Take 50 full packets. The encoder can emit an extra packet for pre-skip/end padding.
        val payloads = readOggPackets(ogg).drop(2).take(50)
        assertEquals(50, payloads.size)
        val pack = directory.resolve("$tag.opuspack")
        OpusPackWriter(Files.newOutputStream(pack).buffered()).use { writer ->
            payloads.forEachIndexed { index, payload ->
                writer.append(RecordedPacket(userId, userId.toInt(), index, index * 960, startMillis + index * 20, 0, payload))
            }
        }
        return pack
    }

    private fun readOggPackets(path: Path): List<ByteArray> = buildList {
        val buffer = ByteBuffer.wrap(Files.readAllBytes(path))
        val packet = ByteArrayOutputStream()
        while (buffer.hasRemaining()) {
            val header = ByteArray(27).also { buffer.get(it) }
            assertEquals("OggS", header.decodeToString(0, 4))
            assertEquals(packet.size() > 0, header[5].toInt() and 1 != 0)
            val segments = ByteArray(header[26].toInt() and 0xff).also { buffer.get(it) }
            for (segment in segments) {
                val length = segment.toInt() and 0xff
                packet.write(ByteArray(length).also { buffer.get(it) })
                if (length < 255) {
                    add(packet.toByteArray())
                    packet.reset()
                }
            }
        }
        assertEquals(0, packet.size())
    }

    private fun energy(samples: FloatArray, frequency: Int, startMillis: Int): Double {
        val start = startMillis * (SAMPLE_RATE / 1000)
        val coefficient = 2 * cos(2 * PI * frequency / SAMPLE_RATE)
        var previous = 0.0
        var penultimate = 0.0
        for (index in start until (start + SAMPLE_RATE / 5)) {
            val current = samples[index] + coefficient * previous - penultimate
            penultimate = previous
            previous = current
        }
        return previous * previous + penultimate * penultimate - coefficient * previous * penultimate
    }

    private fun isAvailable(command: String): Boolean = try {
        runCommand(command, "-version")
        true
    } catch (_: IOException) {
        false
    }

    private fun runCommand(vararg command: String): ByteArray {
        val stdout = directory.resolve("command.stdout")
        val stderr = directory.resolve("command.stderr")
        val process = ProcessBuilder(*command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "${command.first()} timed out")
            assertEquals(0, process.exitValue()) { Files.readString(stderr) }
            return Files.readAllBytes(stdout)
        } finally {
            if (process.isAlive) process.destroyForcibly().onExit().join()
            process.outputStream.close()
        }
    }

    @Test
    fun `rejects a mix that covers far less than the recorded session`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        // 話者の無音区間が詰められると、1 分ぶんの音声が 5 分のセッションに置かれる。
        // 予算内に収まるので以前は黙って短いミックスを保存していた（2026-12-02 の 51 分 → 20 分）。
        val pack = writeTonePack(1, 440, 300_000, "late")

        val failure = assertThrows(RecordingTruncatedException::class.java) {
            FfmpegMixer.mix(listOf(listOf(pack)), directory.resolve("truncated.ogg"), maxEndMillis = 360_000)
        }
        assertTrue(failure.message!!.contains("shorter than the recording"))
        assertTrue(Files.notExists(directory.resolve("truncated.ogg")))
    }

    @Test
    fun `accepts a mix that covers the session within the tolerance`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val pack = writeTonePack(1, 440, 0, "covered")

        // 50 パケット = 1000 ms。末尾の数十 ms の丸めは許容する。
        val result = FfmpegMixer.mix(
            listOf(listOf(pack)), directory.resolve("covered.ogg"), maxEndMillis = 1_000,
        )
        assertEquals(SAMPLE_RATE.toLong(), result.samples)
    }

    @Test
    fun `rejects a recording that cannot fit in the heap instead of crashing`() {
        // 10^10 ms ≒ 115 日。実際にデコードする前に見積もりで弾く。
        assertThrows(RecordingTooLongException::class.java) {
            FfmpegMixer.mix(emptyList(), directory.resolve("too-long.ogg"), maxEndMillis = 10_000_000_000L)
        }
    }

    @Test
    fun `forced disk spill produces the same mix as the heap`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val pack = writeTonePack(1, 440, 0, "spill")
        val heapOutput = directory.resolve("heap.ogg")
        val spillOutput = directory.resolve("spill.ogg")

        val heap = FfmpegMixer.mix(
            listOf(listOf(pack)), heapOutput, maxEndMillis = 1_000, spillThresholdBytes = Long.MAX_VALUE,
        )
        val spilled = FfmpegMixer.mix(
            listOf(listOf(pack)), spillOutput, maxEndMillis = 1_000, spillThresholdBytes = 1,
        )

        assertEquals(heap, spilled)
        assertEquals("OggS", Files.readAllBytes(spillOutput).decodeToString(0, 4))
    }

    @Test
    fun `tolerates a max end that is shorter than the last packet`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val pack = writeTonePack(1, 440, 0, "margin")

        // 50 packets end at 1000 ms; the segment metadata can round that down by one packet.
        val result = FfmpegMixer.mix(
            listOf(listOf(pack)), directory.resolve("margin.ogg"), maxEndMillis = 980,
        )

        assertEquals(FfmpegMixer.Result(1, 50, SAMPLE_RATE.toLong(), 0, false), result)
    }
}
