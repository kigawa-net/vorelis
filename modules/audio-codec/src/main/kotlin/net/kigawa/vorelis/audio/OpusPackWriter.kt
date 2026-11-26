package net.kigawa.vorelis.audio

import java.io.Closeable
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

class OpusPackWriter(output: OutputStream) : Closeable {
    private val data = DataOutputStream(output)
    private val header = ByteBuffer.allocate(OpusPackFormat.RECORD_HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
    private val crc = CRC32()

    init {
        data.writeInt(OpusPackFormat.MAGIC)
        data.writeByte(OpusPackFormat.VERSION)
    }

    fun append(packet: RecordedPacket): Int {
        require(packet.sequence in 0..0xffff)
        require(packet.payload.size <= OpusPackFormat.MAX_PAYLOAD_BYTES)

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
        return OpusPackFormat.RECORD_OVERHEAD_BYTES + packet.payload.size
    }

    override fun close() = data.close()
}
