package net.kigawa.vorelis.audio

import java.io.Closeable
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class OggOpusWriter(private val output: OutputStream, private val serial: Int = Random.nextInt()) : Closeable {
    private var nextSequence = 0
    private var granule = 0L
    private var pendingPage: ByteArray? = null
    private var closed = false

    init {
        val head = littleEndian(19)
            .put("OpusHead".encodeToByteArray())
            .put(1) // Version
            .put(2) // Output channels
            .putShort(0) // Pre-skip
            .putInt(48_000)
            .putShort(0) // Output gain
            .put(0) // Channel mapping family
            .array()
        val vendor = "Vorelis".encodeToByteArray()
        val tags = littleEndian(16 + vendor.size)
            .put("OpusTags".encodeToByteArray())
            .putInt(vendor.size)
            .put(vendor)
            .putInt(0) // User comment count
            .array()
        queuePacket(head, 0, BEGINNING_OF_STREAM)
        queuePacket(tags, 0)
    }

    fun append(packet: RecordedPacket) {
        check(!closed) { "Ogg Opus writer is closed" }
        require(packet.sessionMillis >= 0) { "Session time must be non-negative" }
        val sessionEnd = Math.addExact(Math.multiplyExact(packet.sessionMillis, SAMPLES_PER_MILLISECOND), PACKET_SAMPLES)
        granule = maxOf(sessionEnd, Math.addExact(granule, PACKET_SAMPLES))
        queuePacket(packet.payload, granule)
    }

    private fun queuePacket(packet: ByteArray, endGranule: Long, initialFlags: Int = 0) {
        var offset = 0
        var flags = initialFlags
        while (true) {
            val remaining = packet.size - offset
            val complete = remaining < MAX_SEGMENTS * SEGMENT_BYTES
            val bodySize = if (complete) remaining else MAX_SEGMENTS * SEGMENT_BYTES
            val segmentCount = if (complete) bodySize / SEGMENT_BYTES + 1 else MAX_SEGMENTS
            val page = littleEndian(HEADER_BYTES + segmentCount + bodySize)
                .put("OggS".encodeToByteArray())
                .put(0) // Stream structure version
                .put(flags.toByte())
                .putLong(if (complete) endGranule else -1)
                .putInt(serial)
                .putInt(nextSequence++)
                .putInt(0) // Checksum is calculated when the page is written.
                .put(segmentCount.toByte())
            repeat(segmentCount) { index ->
                val length = minOf(SEGMENT_BYTES, bodySize - index * SEGMENT_BYTES)
                page.put(length.toByte())
            }
            page.put(packet, offset, bodySize)

            flushPage()
            pendingPage = page.array()
            if (complete) return

            offset += bodySize
            flags = CONTINUED_PACKET
        }
    }

    private fun flushPage(endOfStream: Boolean = false) {
        val page = pendingPage ?: return
        pendingPage = null
        if (endOfStream) page[5] = (page[5].toInt() or END_OF_STREAM).toByte()
        ByteBuffer.wrap(page).order(ByteOrder.LITTLE_ENDIAN).putInt(CHECKSUM_OFFSET, oggCrc(page))
        output.write(page)
    }

    override fun close() {
        if (closed) return
        closed = true
        output.use { flushPage(endOfStream = true) }
    }

    private fun littleEndian(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private companion object {
        const val HEADER_BYTES = 27
        const val CHECKSUM_OFFSET = 22
        const val MAX_SEGMENTS = 255
        const val SEGMENT_BYTES = 255
        const val CONTINUED_PACKET = 1
        const val BEGINNING_OF_STREAM = 2
        const val END_OF_STREAM = 4
        const val SAMPLES_PER_MILLISECOND = 48L
        const val PACKET_SAMPLES = 960L
    }
}

// Ogg uses a non-reflected CRC with a zero initial value and no final XOR.
internal fun oggCrc(bytes: ByteArray): Int {
    var crc = 0
    for (byte in bytes) {
        crc = crc xor ((byte.toInt() and 0xff) shl 24)
        repeat(8) {
            crc = (crc shl 1) xor (if (crc < 0) 0x04c11db7 else 0)
        }
    }
    return crc
}
