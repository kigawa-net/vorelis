package net.kigawa.vorelis.spike

import java.io.Closeable
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

internal class OpusPackWriter(output: OutputStream) : Closeable {
    private val data = DataOutputStream(output)
    private val header = ByteBuffer.allocate(36).order(ByteOrder.BIG_ENDIAN)
    private val crc = CRC32()

    init {
        data.write("VOPK".toByteArray(StandardCharsets.US_ASCII))
        data.writeByte(0)
    }

    fun append(packet: RecordedPacket): Int {
        require(packet.sequence in 0..0xffff)
        require(packet.payload.size <= 0xffff)

        header.clear()
        header.putLong(packet.userId)
        header.putInt(packet.ssrc)
        header.putShort(packet.sequence.toShort())
        header.putInt(packet.rtpTimestamp)
        header.putLong(packet.sessionMillis)
        header.putLong(packet.receivedAtNanos)
        header.putShort(packet.payload.size.toShort())

        crc.reset()
        crc.update(header.array())
        crc.update(packet.payload)
        data.write(header.array())
        data.write(packet.payload)
        data.writeInt(crc.value.toInt())
        return header.capacity() + packet.payload.size + Int.SIZE_BYTES
    }

    override fun close() = data.close()

    companion object {
        const val FILE_HEADER_BYTES = 5
    }
}
