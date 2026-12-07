package net.kigawa.vorelis.audio

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OpusPackToOggTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `sorts one user's rotated packs and retains the start time separately`() {
        val first = writePack("2/000001.opuspack", taggedPacket(2, 540, 2), taggedPacket(2, 500, 1))
        val second = writePack("2/000002.opuspack", taggedPacket(2, 580, 3))
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(second, first), output)

        assertEquals(OpusPackToOgg.Result(3, 0, 0, 500, listOf(500L, 540L, 580L)), result)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        assertEquals(listOf(1, 2, 3), audio.map { it.payload[1].toInt() })
        assertEquals(listOf(960L, 1920L, 2880L), audio.map { it.granule })
    }

    @Test
    fun `keeps session positions and fills gaps with silence when requested`() {
        val pack = writePack("input.opuspack", taggedPacket(1, 0, 0), taggedPacket(1, 100, 1))
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(pack), output, preserveGaps = true)

        assertEquals(OpusPackToOgg.Result(2, 0, 0, 0, listOf(0L, 20L, 40L, 60L, 80L, 100L)), result)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        // 0 ms and 100 ms packets plus four 20 ms silence packets at 20..80 ms.
        assertEquals(6, audio.size)
        assertEquals(listOf(960L, 1920L, 2880L, 3840L, 4800L, 5760L), audio.map { it.granule })
        assertEquals(listOf(0, 0xff, 0xff, 0xff, 0xff, 1), audio.map { it.payload[1].toInt() and 0xff })
    }

    @Test
    fun `dense mode without gaps maps frame times back to session times`() {
        val pack = writePack("input.opuspack", taggedPacket(1, 100, 1), taggedPacket(1, 0, 0))
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(pack), output)

        assertEquals(OpusPackToOgg.Result(2, 0, 0, 0, listOf(0L, 100L)), result)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        assertEquals(2, audio.size)
        assertEquals(listOf(960L, 1920L), audio.map { it.granule })
    }

    @Test
    fun `rejects packets from multiple users`() {
        val first = writePack("1/input.opuspack", taggedPacket(1, 0, 1))
        val second = writePack("2/input.opuspack", taggedPacket(2, 20, 2))

        assertThrows(IllegalArgumentException::class.java) {
            OpusPackToOgg.convert(listOf(first, second), directory.resolve("out.ogg"))
        }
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

        assertEquals(OpusPackToOgg.Result(2, 1, 1, 0, listOf(0L, 40L)), result)
        assertEquals(2, result.skippedRecords)
        val audio = readOggPages(Files.readAllBytes(output)).drop(2)
        assertEquals(listOf(0, 2), audio.map { it.payload[1].toInt() })
        assertEquals(listOf(960L, 1920L), audio.map { it.granule })
    }

    @Test
    fun `converts missing and empty inputs to a stream with only headers`() {
        val missing = directory.resolve("missing.opuspack")
        val empty = Files.createFile(directory.resolve("empty.opuspack"))
        val headersOnly = writePack("header.opuspack")
        val output = directory.resolve("out.ogg")

        val result = OpusPackToOgg.convert(listOf(missing, empty, headersOnly), output)

        assertEquals(OpusPackToOgg.Result(0, 0, 0, null), result)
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
