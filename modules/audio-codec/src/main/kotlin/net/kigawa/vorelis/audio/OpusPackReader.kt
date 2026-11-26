package net.kigawa.vorelis.audio

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32

class OpusPackReader(private val input: InputStream) : Closeable {
    sealed interface Record {
        data class Packet(val value: RecordedPacket) : Record
        data object CrcMismatch : Record
        data object Truncated : Record
    }

    private var headerRead = false
    private var finished = false

    /** An incomplete tail is reported once. A CRC error leaves the reader at the next record. */
    fun read(): Record? {
        if (finished) return null
        if (!headerRead) {
            val bytes = input.readNBytes(OpusPackFormat.FILE_HEADER_BYTES)
            if (bytes.isEmpty()) return endOfFile()
            if (bytes.size < OpusPackFormat.FILE_HEADER_BYTES) return endOfFile(Record.Truncated)
            val header = ByteBuffer.wrap(bytes)
            if (header.int != OpusPackFormat.MAGIC || header.get().toInt() != OpusPackFormat.VERSION) {
                throw IOException("Invalid or unsupported OpusPack header")
            }
            headerRead = true
        }

        val bytes = input.readNBytes(OpusPackFormat.RECORD_HEADER_BYTES)
        if (bytes.isEmpty()) return endOfFile()
        if (bytes.size < OpusPackFormat.RECORD_HEADER_BYTES) return endOfFile(Record.Truncated)
        val header = ByteBuffer.wrap(bytes)
        val payloadLength = header.getShort(bytes.size - Short.SIZE_BYTES).toInt() and 0xffff
        val payload = input.readNBytes(payloadLength)
        if (payload.size < payloadLength) return endOfFile(Record.Truncated)
        val checksum = input.readNBytes(OpusPackFormat.CRC_BYTES)
        if (checksum.size < OpusPackFormat.CRC_BYTES) return endOfFile(Record.Truncated)

        val crc = CRC32()
        crc.update(bytes)
        crc.update(payload)
        if (crc.value.toInt() != ByteBuffer.wrap(checksum).int) return Record.CrcMismatch

        return Record.Packet(
            RecordedPacket(
                userId = header.long,
                ssrc = header.int,
                sequence = header.short.toInt() and 0xffff,
                rtpTimestamp = header.int,
                sessionMillis = header.long,
                receivedAtNanos = header.long,
                payload = payload,
            ),
        )
    }

    private fun endOfFile(record: Record? = null): Record? {
        finished = true
        return record
    }

    override fun close() = input.close()
}
