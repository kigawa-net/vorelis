package net.kigawa.vorelis.ffmpeg

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PcmMixerTest {
    @Test
    fun `places stereo frames at their offsets and clips only the final sum`() {
        val mixer = PcmMixer()
        mixer.add(1, FloatBuffer.wrap(floatArrayOf(0.75f, -0.75f, 0.75f, -0.75f)))
        mixer.add(1, FloatBuffer.wrap(floatArrayOf(0.5f, -0.5f, 0.5f, -0.5f, 0.25f, -0.25f)))
        mixer.add(2, FloatBuffer.wrap(floatArrayOf(-0.5f, 0.5f)))

        val result = mixer.finish()

        assertEquals(4L, result.frames)
        assertEquals(2L, result.clipped)
        assertFalse(result.silent)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, -1f, 0.75f, -0.75f, 0.25f, -0.25f), result.toFloatArray(), 0f)
    }

    @Test
    fun `detects silence after cancellation`() {
        val mixer = PcmMixer()
        mixer.add(2, FloatBuffer.wrap(floatArrayOf(0.5f, -0.25f)))
        mixer.add(2, FloatBuffer.wrap(floatArrayOf(-0.5f, 0.25f)))

        val result = mixer.finish()

        assertEquals(3L, result.frames)
        assertEquals(0L, result.clipped)
        assertTrue(result.silent)
    }

    @Test
    fun `preallocated frame count produces the same samples as dynamic growth`() {
        fun mix(mixer: PcmMixer): FloatArray {
            mixer.add(0, FloatBuffer.wrap(floatArrayOf(0.5f, -0.5f)))
            mixer.add(2, FloatBuffer.wrap(floatArrayOf(0.25f, -0.25f, 0.75f, -0.75f)))
            return mixer.finish().toFloatArray()
        }

        assertArrayEquals(mix(PcmMixer()), mix(PcmMixer(maxFrames = 3)), 0f)
    }

    @Test
    fun `disk backed buffer matches the heap buffer across segment boundaries`(@TempDir directory: Path) {
        fun run(buffer: PcmBuffer): Pair<PcmStats, List<Float>> {
            buffer.add(0, FloatBuffer.wrap(floatArrayOf(0.5f, -0.5f, 0.25f, -0.25f)))
            buffer.add(2, FloatBuffer.wrap(floatArrayOf(0.75f, -0.75f, 1.5f, -1.5f)))
            val stats = buffer.clamp()
            val samples = List((stats.frames * CHANNELS).toInt()) { buffer.get(it.toLong()) }
            return stats to samples
        }

        val heap = run(HeapPcmBuffer(4))
        // segmentFrames = 1 にして、毎フレームでマッピングをまたがせる。
        val spilled = run(FilePcmBuffer(directory.resolve("mix.pcm"), capacityFrames = 4, segmentFrames = 1))

        assertEquals(heap.first, spilled.first)
        assertEquals(heap.second, spilled.second)
        assertEquals((4 * CHANNELS).toInt(), spilled.second.size)
    }

    @Test
    fun `wave output is identical whether the samples are on the heap or on disk`(@TempDir directory: Path) {
        fun render(spill: Path?): ByteArray {
            val mixer = PcmMixer(maxFrames = 3, spillFile = spill)
            mixer.add(0, FloatBuffer.wrap(floatArrayOf(0.1f, 0.2f)))
            mixer.add(1, FloatBuffer.wrap(floatArrayOf(0.3f, -0.4f, 0.5f, -0.6f)))
            val output = directory.resolve(if (spill == null) "heap.wav" else "spilled.wav")
            mixer.finish().writeWave(output)
            return Files.readAllBytes(output)
        }

        assertArrayEquals(render(null), render(directory.resolve("mix.pcm")))
    }

    @Test
    fun `raw output is identical on the heap and on disk`(@TempDir directory: Path) {
        fun render(spill: Path?): ByteArray {
            val mixer = PcmMixer(maxFrames = 3, spillFile = spill)
            mixer.add(0, FloatBuffer.wrap(floatArrayOf(0.1f, 0.2f)))
            mixer.add(1, FloatBuffer.wrap(floatArrayOf(0.3f, -0.4f, 0.5f, -0.6f)))
            val output = directory.resolve(if (spill == null) "heap.f32" else "spilled.f32")
            mixer.finish().writeRaw(output)
            return Files.readAllBytes(output)
        }

        val heap = render(null)
        assertEquals(3 * FRAME_BYTES, heap.size)
        val floats = ByteBuffer.wrap(heap).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        assertArrayEquals(floatArrayOf(0.1f, 0.2f, 0.3f, -0.4f, 0.5f, -0.6f), FloatArray(6) { floats.get(it) }, 0f)
        assertArrayEquals(heap, render(directory.resolve("mix.pcm")))
    }
}
