package net.kigawa.vorelis.audio

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OpusPackToOggTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `sorts rotated packs and users by time with unsigned ID tie breaking`() {
        val first = writePack("2/000001.opuspack", taggedPacket(2, 40, 4), taggedPacket(2, 0, 1))
        val second = writePack("2/000002.opuspack", taggedPacket(2, 80, 5))
        val other = writePack("18446744073709551615/000001.opuspack", taggedPacket(-1, 20, 3))
        val last = writePack("1/000001.opuspack", taggedPacket(1, 20, 2))
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(second, other, first, last), output)

        assertEquals(OpusPackToOgg.Result(5, 0, 0), result)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        assertEquals(listOf(1, 2, 3, 4, 5), audio.map { it.payload[1].toInt() })
        assertEquals(listOf(960L, 1920L, 2880L, 3840L, 4800L), audio.map { it.granule })
    }

    @Test
    fun `skips and counts a CRC mismatch and a truncated tail independently`() {
        val packets = List(4) { taggedPacket(1, it * 20L, it) }
        val pack = writePack("input.opuspack", *packets.toTypedArray())
        val bytes = Files.readAllBytes(pack)
        val recordBytes = OpusPackFormat.RECORD_OVERHEAD_BYTES + 3
        val badCrc = OpusPackFormat.FILE_HEADER_BYTES + 2 * recordBytes - 1
        bytes[badCrc] = (bytes[badCrc].toInt() xor 1).toByte()
        Files.write(pack, bytes.copyOf(bytes.size - 1))
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(pack), output)

        assertEquals(OpusPackToOgg.Result(2, 1, 1), result)
        assertEquals(2, result.skippedRecords)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        assertEquals(listOf(0, 2), audio.map { it.payload[1].toInt() })
        assertEquals(listOf(960L, 2880L), audio.map { it.granule })
    }

    @Test
    fun `converts missing and empty inputs to a stream with only headers`() {
        val missing = directory.resolve("missing.opuspack")
        val empty = Files.createFile(directory.resolve("empty.opuspack"))
        val headersOnly = writePack("header.opuspack")
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(missing, empty, headersOnly), output)

        assertEquals(OpusPackToOgg.Result(0, 0, 0), result)
        assertEquals(listOf(2, 4), readOggPages(Files.readAllBytes(output)).map { it.flags })
    }

    private fun taggedPacket(userId: Long, millis: Long, marker: Int) =
        opusPacket(userId, millis, byteArrayOf(0xf8.toByte(), marker.toByte(), 0xfe.toByte()))

    private fun writePack(name: String, vararg packets: RecordedPacket): Path {
        val file = directory.resolve(name)
        Files.createDirectories(file.parent)
        Files.newOutputStream(file).use { stream ->
            OpusPackWriter(stream).use { writer -> packets.forEach(writer::append) }
        }
        return file
    }
}
