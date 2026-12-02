package net.kigawa.vorelis.ffmpeg

import java.nio.FloatBuffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        val samples = FloatArray(result.pcm.remaining())
        result.pcm.get(samples)
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, -1f, 0.75f, -0.75f, 0.25f, -0.25f), samples, 0f)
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
            val result = mixer.finish()
            val samples = FloatArray(result.pcm.remaining())
            result.pcm.get(samples)
            return samples
        }

        assertArrayEquals(mix(PcmMixer()), mix(PcmMixer(maxFrames = 3)), 0f)
    }
}
