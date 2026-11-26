package net.kigawa.vorelis.audio

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class OpusPackWriterTest {
    @Test
    fun `writes the v0 header and a record in big-endian order with CRC32`() {
        val packet = RecordedPacket(
            userId = 0x0102030405060708L,
            ssrc = 0x89abcdef.toInt(),
            sequence = 0xfedc,
            rtpTimestamp = 0x10203040,
            sessionMillis = 0x1112131415161718L,
            receivedAtNanos = 0x9192939495969798uL.toLong(),
            payload = byteArrayOf(0xfe.toByte(), 0xed.toByte(), 0x01),
        )
        val output = ByteArrayOutputStream()
        OpusPackWriter(output).use { assertEquals(43, it.append(packet)) }

        val expected = HexFormat.ofDelimiter(" ").parseHex(
            "56 4f 50 4b 00 01 02 03 04 05 06 07 08 89 ab cd ef fe dc 10 20 30 40 " +
                "11 12 13 14 15 16 17 18 91 92 93 94 95 96 97 98 00 03 fe ed 01 a8 86 b6 8d",
        )
        assertArrayEquals(expected, output.toByteArray())

        OpusPackReader(ByteArrayInputStream(expected)).use { reader ->
            val decoded = (reader.read() as OpusPackReader.Record.Packet).value
            assertEquals(packet, decoded.copy(payload = packet.payload))
            assertArrayEquals(packet.payload, decoded.payload)
            assertNull(reader.read())
        }
    }
}
