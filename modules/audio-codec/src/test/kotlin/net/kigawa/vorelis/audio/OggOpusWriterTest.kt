package net.kigawa.vorelis.audio

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OggOpusWriterTest {
    @Test
    fun `writes exact Opus headers and checksummed Ogg pages with a 255 byte packet`() {
        val payload = ByteArray(255) { it.toByte() }
        val pages = readOggPages(writePackets(opusPacket(1, 0, payload)))
        val (head, tags, audio) = pages

        assertEquals(3, pages.size)
        assertEquals(listOf(2, 0, 4), pages.map { it.flags })
        assertEquals(listOf(0, 1, 2), pages.map { it.sequence })
        assertEquals(listOf(0L, 0L, 960L), pages.map { it.granule })
        assertEquals(listOf(0x12345678, 0x12345678, 0x12345678), pages.map { it.serial })
        assertEquals(0x89a1897f.toInt(), oggCrc("123456789".encodeToByteArray()))
        assertEquals(0xc39c1fbb.toInt(), head.checksum)
        assertArrayEquals(hex("4f707573486561640102000080bb0000000000"), head.payload)
        assertArrayEquals(hex("4f7075735461677307000000566f72656c697300000000"), tags.payload)
        assertEquals(listOf(255, 0), audio.lacing)
        assertArrayEquals(payload, audio.payload)
    }

    @Test
    fun `uses the session clock, advances overlaps and retains gaps`() {
        val packets = listOf(10L, 30L, 30L, 50L, 110L, 130L).map { opusPacket(1, it) }
        val pages = readOggPages(writePackets(*packets.toTypedArray()))
        assertEquals(listOf(1440L, 2400L, 3360L, 4320L, 6240L, 7200L), pages.drop(2).map { it.granule })
    }

    @Test
    fun `terminates an empty stream on OpusTags`() {
        val pages = readOggPages(writePackets())
        assertEquals(listOf(2, 4), pages.map { it.flags })
        assertEquals(listOf(0L, 0L), pages.map { it.granule })
    }

    @Test
    fun `continues an exact full page packet with a zero lacing value`() {
        val payload = ByteArray(255 * 255) { it.toByte() }
        val (start, end) = readOggPages(writePackets(opusPacket(1, 0, payload))).drop(2)
        assertEquals(List(255) { 255 }, start.lacing)
        assertEquals(-1L, start.granule)
        assertEquals(0, start.flags)
        assertEquals(listOf(0), end.lacing)
        assertEquals(960L, end.granule)
        assertEquals(5, end.flags)
        assertArrayEquals(payload, start.payload)
        assertArrayEquals(byteArrayOf(), end.payload)
    }

    @Test
    fun `ffprobe identifies the stream as Opus`(@TempDir directory: Path) {
        val available = try {
            ProcessBuilder("ffprobe", "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0
        } catch (_: IOException) {
            false
        }
        assumeTrue(available, "ffprobe is unavailable")

        val output = Files.write(directory.resolve("audio.ogg"), writePackets(opusPacket(1, 0), opusPacket(1, 20)))
        val process = ProcessBuilder(
            "ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries", "stream=codec_name",
            "-of", "default=noprint_wrappers=1", output.toString(),
        ).redirectErrorStream(true).start()
        val probe = process.inputStream.bufferedReader().use { it.readText().trim() }
        assertEquals(0, process.waitFor(), probe)
        assertEquals("codec_name=opus", probe)
    }

    private fun writePackets(vararg packets: RecordedPacket): ByteArray {
        val output = ByteArrayOutputStream()
        OggOpusWriter(output, serial = 0x12345678).use { writer -> packets.forEach(writer::append) }
        return output.toByteArray()
    }
}

internal fun opusPacket(userId: Long, millis: Long, payload: ByteArray = hex("f8fffe")) =
    RecordedPacket(userId, 1, 0, 0, millis, 0, payload)

internal fun hex(value: String): ByteArray = HexFormat.of().parseHex(value)

internal data class OggPage(
    val flags: Int,
    val granule: Long,
    val serial: Int,
    val sequence: Int,
    val checksum: Int,
    val lacing: List<Int>,
    val payload: ByteArray,
)

internal fun readOggPages(bytes: ByteArray): List<OggPage> = buildList {
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    while (buffer.hasRemaining()) {
        val start = buffer.position()
        assertArrayEquals("OggS".encodeToByteArray(), ByteArray(4).also { buffer.get(it) })
        assertEquals(0, buffer.get().toInt())
        val flags = buffer.get().toInt()
        val granule = buffer.long
        val serial = buffer.int
        val sequence = buffer.int
        val crc = buffer.int
        val lacing = List(buffer.get().toInt() and 0xff) { buffer.get().toInt() and 0xff }
        val payload = ByteArray(lacing.sum()).also { buffer.get(it) }
        val page = bytes.copyOfRange(start, buffer.position())
        page.fill(0, 22, 26)
        assertEquals(crc, oggCrc(page))
        add(OggPage(flags, granule, serial, sequence, crc, lacing, payload))
    }
}
