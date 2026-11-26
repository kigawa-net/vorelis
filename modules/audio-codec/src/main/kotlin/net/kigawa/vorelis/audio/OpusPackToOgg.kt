package net.kigawa.vorelis.audio

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

object OpusPackToOgg {
    data class Result(
        val writtenRecords: Int,
        val crcMismatches: Int,
        val truncatedRecords: Int,
    ) {
        val skippedRecords: Int get() = crcMismatches + truncatedRecords
    }

    fun convert(inputs: Iterable<Path>, output: Path): Result {
        val packets = mutableListOf<RecordedPacket>()
        var crcMismatches = 0
        var truncatedRecords = 0
        val outputExists = Files.exists(output)
        for (file in inputs) {
            val input = try {
                require(!outputExists || !Files.isSameFile(file, output)) {
                    "Output must differ from OpusPack input: $file"
                }
                Files.newInputStream(file).buffered()
            } catch (_: NoSuchFileException) {
                continue
            }
            OpusPackReader(input).use { reader ->
                while (true) {
                    when (val record = reader.read()) {
                        is OpusPackReader.Record.Packet -> packets.add(record.value)
                        OpusPackReader.Record.CrcMismatch -> crcMismatches++
                        OpusPackReader.Record.Truncated -> truncatedRecords++
                        null -> break
                    }
                }
            }
        }

        packets.sortWith(compareBy<RecordedPacket> { it.sessionMillis }.thenBy { it.userId.toULong() })
        Files.newOutputStream(output).buffered().use { stream ->
            OggOpusWriter(stream).use { writer -> packets.forEach(writer::append) }
        }
        return Result(packets.size, crcMismatches, truncatedRecords)
    }
}
