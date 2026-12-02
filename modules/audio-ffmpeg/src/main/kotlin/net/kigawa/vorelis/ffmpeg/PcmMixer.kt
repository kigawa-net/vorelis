package net.kigawa.vorelis.ffmpeg

import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.channels.FileChannel
import java.nio.channels.WritableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

internal const val SAMPLE_RATE = 48_000
internal const val CHANNELS = 2
internal const val FRAME_BYTES = CHANNELS * Float.SIZE_BYTES
private const val WAVE_HEADER_BYTES = 56

/** ヒープ上のバッファは Float 配列なので、インデックスが Int に収まる範囲に限る。 */
internal const val MAX_HEAP_FRAMES = Int.MAX_VALUE.toLong() / CHANNELS

/**
 * MappedByteBuffer は 1 つあたり 2 GiB までしかマップできないため、512 MiB ずつに分割する。
 */
internal const val DEFAULT_SEGMENT_FRAMES = 64L * 1024 * 1024

internal data class PcmStats(val frames: Long, val clipped: Long, val silent: Boolean)

/** ミックス中の PCM の置き場所。短い録音はヒープ、長い録音はディスク（mmap）を使う。 */
internal interface PcmBuffer {
    val frames: Long
    fun add(startFrame: Long, pcm: FloatBuffer)
    fun clamp(): PcmStats
    fun writeLittleEndian(out: DataOutputStream)

    /** ミックス結果を f32le の生 PCM として書き出す。WAV の 4 GiB 上限がない。 */
    fun writeRaw(out: WritableByteChannel)
    fun get(index: Long): Float
}

/** ヒープ上のバッファ。セッション長が分かっていれば最初から確保して倍々コピーのピークを避ける。 */
internal class HeapPcmBuffer(maxFrames: Long = 0) : PcmBuffer {
    private var samples = FloatArray(
        if (maxFrames > 0) (maxFrames.coerceAtMost(MAX_HEAP_FRAMES) * CHANNELS).toInt() else 0,
    )
    override var frames: Long = 0
        private set

    override fun add(startFrame: Long, pcm: FloatBuffer) {
        require(startFrame >= 0 && pcm.remaining() % CHANNELS == 0)
        if (!pcm.hasRemaining()) return
        val endFrame = Math.addExact(startFrame, (pcm.remaining() / CHANNELS).toLong())
        require(endFrame <= MAX_HEAP_FRAMES) { "Mix is too long for an in-memory buffer" }
        val start = (startFrame * CHANNELS).toInt()
        val end = (endFrame * CHANNELS).toInt()
        if (end > samples.size) {
            val capacity = (samples.size * 2L).coerceIn(end.toLong(), MAX_HEAP_FRAMES * CHANNELS)
            samples = samples.copyOf(capacity.toInt())
        }
        for (index in start until end) {
            samples[index] += pcm.get()
        }
        if (endFrame > frames) frames = endFrame
    }

    override fun clamp(): PcmStats {
        var clipped = 0L
        var silent = true
        for (index in 0 until (frames * CHANNELS).toInt()) {
            val sum = samples[index]
            val limited = sum.coerceIn(-1f, 1f)
            if (sum < -1f || sum > 1f) clipped++
            if (limited != 0f) silent = false
            samples[index] = limited
        }
        return PcmStats(frames, clipped, silent)
    }

    override fun writeLittleEndian(out: DataOutputStream) {
        for (index in 0 until (frames * CHANNELS).toInt()) {
            out.writeInt(Integer.reverseBytes(samples[index].toRawBits()))
        }
    }

    override fun writeRaw(out: WritableByteChannel) {
        val chunkFrames = 64 * 1024L
        val chunk = ByteBuffer.allocate((chunkFrames * CHANNELS * Float.SIZE_BYTES).toInt())
            .order(ByteOrder.LITTLE_ENDIAN)
        val floats = chunk.asFloatBuffer()
        var frame = 0L
        while (frame < frames) {
            val count = minOf(chunkFrames, frames - frame).toInt()
            floats.clear()
            floats.put(samples, (frame * CHANNELS).toInt(), count * CHANNELS)
            chunk.position(0).limit(floats.position() * Float.SIZE_BYTES)
            while (chunk.hasRemaining()) out.write(chunk)
            frame += count
        }
    }

    override fun get(index: Long): Float = samples[index.toInt()]
}

/**
 * ディスク上のバッファ。ヒープをほぼ使わず、録音の長さはディスク容量（と WAV の RIFF 上限）で決まる。
 * セグメントごとに mmap するので、1 回のマップが 2 GiB を超えることはない。
 */
internal class FilePcmBuffer(
    file: Path,
    private val capacityFrames: Long,
    private val segmentFrames: Long = DEFAULT_SEGMENT_FRAMES,
) : PcmBuffer {
    private val channel = FileChannel.open(file, CREATE, WRITE, READ, TRUNCATE_EXISTING)
    private val segments = ArrayList<FloatBuffer>()
    private val segmentBytes = ArrayList<ByteBuffer>()

    override var frames: Long = 0
        private set

    private fun segment(frame: Long): FloatBuffer {
        val index = (frame / segmentFrames).toInt()
        while (segments.size <= index) {
            val ordinal = segments.size.toLong()
            val startFrame = ordinal * segmentFrames
            val segmentLength = minOf(segmentFrames, capacityFrames - startFrame)
            require(segmentLength > 0) { "Mix exceeds the allocated buffer" }
            val mapped = channel.map(
                FileChannel.MapMode.READ_WRITE,
                startFrame * FRAME_BYTES,
                segmentLength * FRAME_BYTES,
            ).order(ByteOrder.LITTLE_ENDIAN)
            // asFloatBuffer() はこのバッファのバイト順を引き継ぐ。
            segments += mapped.asFloatBuffer()
            segmentBytes += mapped
        }
        return segments[index]
    }

    override fun add(startFrame: Long, pcm: FloatBuffer) {
        require(startFrame >= 0 && pcm.remaining() % CHANNELS == 0)
        if (!pcm.hasRemaining()) return
        val endFrame = Math.addExact(startFrame, (pcm.remaining() / CHANNELS).toLong())
        require(endFrame <= capacityFrames) { "Mix exceeds the allocated buffer" }
        var frame = startFrame
        while (pcm.hasRemaining()) {
            val floats = segment(frame)
            val offset = ((frame % segmentFrames) * CHANNELS).toInt()
            for (channel in 0 until CHANNELS) {
                floats.put(offset + channel, floats.get(offset + channel) + pcm.get())
            }
            frame++
        }
        if (frame > frames) frames = frame
    }

    override fun clamp(): PcmStats {
        var clipped = 0L
        var silent = true
        var frame = 0L
        while (frame < frames) {
            val floats = segment(frame)
            val start = ((frame % segmentFrames) * CHANNELS).toInt()
            val available = minOf((floats.limit() - start).toLong(), (frames - frame) * CHANNELS).toInt()
            for (index in start until start + available) {
                val sum = floats.get(index)
                val limited = sum.coerceIn(-1f, 1f)
                if (sum < -1f || sum > 1f) clipped++
                if (limited != 0f) silent = false
                floats.put(index, limited)
            }
            frame += available / CHANNELS
        }
        return PcmStats(frames, clipped, silent)
    }

    override fun writeLittleEndian(out: DataOutputStream) {
        var frame = 0L
        while (frame < frames) {
            val floats = segment(frame)
            val start = ((frame % segmentFrames) * CHANNELS).toInt()
            val available = minOf((floats.limit() - start).toLong(), (frames - frame) * CHANNELS).toInt()
            for (index in start until start + available) {
                out.writeInt(Integer.reverseBytes(floats.get(index).toRawBits()))
            }
            frame += available / CHANNELS
        }
    }

    override fun writeRaw(out: WritableByteChannel) {
        val totalBytes = frames * FRAME_BYTES
        var written = 0L
        var index = 0
        while (written < totalBytes) {
            val bytes = segmentBytes[index]
            val length = minOf(bytes.capacity().toLong(), totalBytes - written).toInt()
            val view = bytes.duplicate().position(0).limit(length)
            while (view.hasRemaining()) out.write(view)
            written += length
            index++
        }
    }

    override fun get(index: Long): Float {
        val frame = index / CHANNELS
        val channel = index % CHANNELS
        val floats = segment(frame)
        return floats.get(((frame % segmentFrames) * CHANNELS + channel).toInt())
    }
}

internal class PcmMixer(maxFrames: Long = 0, spillFile: Path? = null) {
    private val buffer: PcmBuffer = if (spillFile != null) {
        require(maxFrames > 0) { "spillFile requires a known session length" }
        FilePcmBuffer(spillFile, maxFrames)
    } else {
        HeapPcmBuffer(maxFrames)
    }

    fun add(startFrame: Long, pcm: FloatBuffer) = buffer.add(startFrame, pcm)

    fun finish(): MixedPcm {
        val stats = buffer.clamp()
        return MixedPcm(buffer, stats.clipped, stats.silent)
    }
}

internal class MixedPcm(
    private val buffer: PcmBuffer,
    val clipped: Long,
    val silent: Boolean,
) {
    val frames: Long get() = buffer.frames

    /** テスト用に全サンプルをコピーする。 */
    fun toFloatArray(): FloatArray {
        val samples = FloatArray((frames * CHANNELS).toInt())
        for (index in samples.indices) {
            samples[index] = buffer.get(index.toLong())
        }
        return samples
    }

    /** 生の f32le PCM を書き出す。RIFF WAV と違い 4 GiB を超えても扱える。 */
    fun writeRaw(path: Path) {
        FileChannel.open(path, CREATE, WRITE, TRUNCATE_EXISTING).use { buffer.writeRaw(it) }
    }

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
            buffer.writeLittleEndian(output)
        }
    }
}
