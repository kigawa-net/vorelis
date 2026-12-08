package net.kigawa.vorelis.worker

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.transcription.TranscriptionResult
import net.kigawa.vorelis.transcription.TranscriptionSegment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class AudioChunkerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `merges chunk results onto the session timeline`() {
        val chunks = listOf(
            AudioChunk(0, 2_000, directory.resolve("a.ogg")),
            AudioChunk(2_000, 2_000, directory.resolve("b.ogg")),
        )
        val results = listOf(
            TranscriptionResult("first", "ja", 1.9, listOf(TranscriptionSegment(0, 1_000, "a"))),
            TranscriptionResult("second", "ja", 1.9, listOf(TranscriptionSegment(0, 1_000, "b"))),
        )

        val merged = mergeChunkResults(chunks, results)

        assertEquals("first second", merged.text)
        assertEquals("ja", merged.language)
        assertEquals(4.0, merged.durationSeconds)
        assertEquals(
            listOf(TranscriptionSegment(0, 1_000, "a"), TranscriptionSegment(2_000, 3_000, "b")),
            merged.segments,
        )
    }

    @Test
    fun `a result that stops early does not cover the chunk`() {
        val chunk = AudioChunk(0, 120_000, directory.resolve("a.ogg"))

        val truncated = TranscriptionResult("loop", "ja", 120.0, listOf(TranscriptionSegment(0, 20_000, "x")))
        val complete = TranscriptionResult("full", "ja", 120.0, listOf(TranscriptionSegment(0, 100_000, "x")))

        assertTrue(!coversChunk(chunk, truncated))
        assertTrue(coversChunk(chunk, complete))
    }

    @Test
    fun `retried chunks keep timestamps relative to the parent chunk`() = runBlocking {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val input = directory.resolve("retry.ogg")
        runCommand(
            "ffmpeg", "-v", "error", "-f", "lavfi",
            "-i", "sine=frequency=440:sample_rate=48000:duration=120",
            "-c:a", "libopus", "-frame_duration", "20", input.toString(),
        )
        val parent = AudioChunk(120_000, 120_000, input)
        var calls = 0

        val merged = transcribeChunkWithRetry(parent, directory.resolve("retries")) { target ->
            calls++
            if (calls == 1) {
                // 最初の 120 秒チャンクは 20 秒でループして打ち切られた、という想定。
                TranscriptionResult("loop", "ja", 120.0, listOf(TranscriptionSegment(0, 20_000, "loop")))
            } else {
                TranscriptionResult("ok", "ja", 30.0, listOf(TranscriptionSegment(0, target.durationMillis, "ok")))
            }
        }

        assertTrue(calls > 1, "the chunk should be split again")
        // opus のパケット境界で末尾に数ミリ秒の端数チャンクができることがある。
        assertTrue(merged.segments.all { it.endMillis <= parent.durationMillis + 1_000 })

        val outer = mergeChunkResults(listOf(parent), listOf(merged))
        assertTrue(
            outer.segments.all { it.endMillis <= parent.startMillis + parent.durationMillis + 1_000 },
            "the parent offset must be added exactly once: ${outer.segments.map { it.endMillis }}",
        )
    }

    @Test
    fun `splits audio into chunks with cumulative start times`() {
        assumeTrue(isAvailable("ffmpeg") && isAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val input = directory.resolve("tone.ogg")
        runCommand(
            "ffmpeg", "-v", "error", "-f", "lavfi",
            "-i", "sine=frequency=440:sample_rate=48000:duration=5",
            "-c:a", "libopus", "-frame_duration", "20", input.toString(),
        )

        val chunks = AudioChunker.split(input, directory.resolve("chunks"), chunkSeconds = 2)

        assertEquals(3, chunks.size)
        assertEquals(0, chunks[0].startMillis)
        assertTrue(chunks[1].startMillis >= 1_900)
        assertTrue(chunks[2].startMillis >= 3_900)
        assertTrue(chunks.sumOf { it.durationMillis } in 4_900L..5_100L)
    }

    @Test
    fun `dense track times map back onto the session timeline`() {
        // 2 パケット (0 ms, 100 ms) を詰めた密な音声。20 ms 単位で対応する。
        val mapping = listOf(0L, 100L)

        assertEquals(0L, denseToSession(0, mapping))
        assertEquals(10L, denseToSession(10, mapping))
        assertEquals(100L, denseToSession(20, mapping))
        assertEquals(115L, denseToSession(35, mapping))
        // 範囲外は両端に丸める。
        assertEquals(0L, denseToSession(-5, mapping))
        assertEquals(119L, denseToSession(39, mapping))
        assertEquals(100L, denseToSession(10_000, mapping))
        // 写像が無ければ恒等写像。
        assertEquals(42L, denseToSession(42, emptyList()))
    }

    private fun isAvailable(command: String): Boolean = try {
        runCommand(command, "-version")
        true
    } catch (_: IOException) {
        false
    }

    private fun runCommand(vararg command: String): ByteArray {
        val stdout = Files.createTempFile(directory, "stdout", ".txt")
        val stderr = Files.createTempFile(directory, "stderr", ".txt")
        val process = ProcessBuilder(*command)
            .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "${command.first()} timed out")
            assertEquals(0, process.exitValue()) { Files.readString(stderr) }
            return Files.readAllBytes(stdout)
        } finally {
            if (process.isAlive) process.destroyForcibly().onExit().join()
            process.outputStream.close()
        }
    }
}
