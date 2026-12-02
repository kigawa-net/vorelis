package net.kigawa.vorelis.ffmpeg

import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.file.Files
import java.nio.file.Path

internal const val SAMPLE_RATE = 48_000
internal const val CHANNELS = 2
internal const val FRAME_BYTES = CHANNELS * Float.SIZE_BYTES
private const val WAVE_HEADER_BYTES = 56
private const val MAX_WAVE_FRAMES = (0xffffffffL - (WAVE_HEADER_BYTES - 8)) / FRAME_BYTES

internal class PcmMixer(maxFrames: Long = 0) {
    // 長い録音では倍々コピーのたびに一時的に 1.5 倍のメモリを使う。セッションの
    // 長さが分かっている場合は最初から確保して、ピークを抑える（ADR 0002 追記）。
    private var samples = FloatArray(
        if (maxFrames > 0) {
            (maxFrames.coerceAtMost(MAX_WAVE_FRAMES) * CHANNELS).toInt()
        } else {
            0
        },
    )
    private var sampleCount = 0

    fun add(startFrame: Long, pcm: FloatBuffer) {
        require(startFrame >= 0 && pcm.remaining() % CHANNELS == 0)
        if (!pcm.hasRemaining()) return
        val endFrame = Math.addExact(startFrame, (pcm.remaining() / CHANNELS).toLong())
        require(endFrame <= MAX_WAVE_FRAMES) { "Mix is too long for a RIFF WAV file" }

        val start = startFrame.toInt() * CHANNELS
        val end = endFrame.toInt() * CHANNELS
        if (end > samples.size) {
            val capacity = (samples.size * 2L).coerceIn(end.toLong(), MAX_WAVE_FRAMES * CHANNELS)
            samples = samples.copyOf(capacity.toInt())
        }
        for (index in start until end) {
            samples[index] += pcm.get()
        }
        sampleCount = maxOf(sampleCount, end)
    }

    fun finish(): MixedPcm {
        var clipped = 0L
        var silent = true
        for (index in 0 until sampleCount) {
            val sum = samples[index]
            val limited = sum.coerceIn(-1f, 1f)
            if (sum < -1f || sum > 1f) clipped++
            if (limited != 0f) silent = false
            samples[index] = limited
        }
        return MixedPcm(FloatBuffer.wrap(samples, 0, sampleCount), clipped, silent)
    }
}

internal data class MixedPcm(val pcm: FloatBuffer, val clipped: Long, val silent: Boolean) {
    val frames: Long get() = pcm.remaining().toLong() / CHANNELS

    fun writeWave(path: Path) {
        val dataBytes = frames * FRAME_BYTES
        val header = ByteBuffer.allocate(WAVE_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".encodeToByteArray())
            .putInt((WAVE_HEADER_BYTES - 8 + dataBytes).toInt())
            .put("WAVEfmt ".encodeToByteArray())
            .putInt(16)
            .putShort(3) // IEEE float
            .putShort(CHANNELS.toShort())
            .putInt(SAMPLE_RATE)
            .putInt(SAMPLE_RATE * FRAME_BYTES)
            .putShort(FRAME_BYTES.toShort())
            .putShort(Float.SIZE_BITS.toShort())
            .put("fact".encodeToByteArray())
            .putInt(Int.SIZE_BYTES)
            .putInt(frames.toInt())
            .put("data".encodeToByteArray())
            .putInt(dataBytes.toInt())
        DataOutputStream(Files.newOutputStream(path).buffered()).use { output ->
            output.write(header.array())
            val samples = pcm.duplicate()
            while (samples.hasRemaining()) {
                output.writeInt(Integer.reverseBytes(samples.get().toRawBits()))
            }
        }
    }
}
