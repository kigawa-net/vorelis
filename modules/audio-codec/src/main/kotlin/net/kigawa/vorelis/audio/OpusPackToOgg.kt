package net.kigawa.vorelis.audio

import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

object OpusPackToOgg {
    data class Result(
        val writtenRecords: Int,
        val crcMismatches: Int,
        val truncatedRecords: Int,
        val firstSessionMillis: Long?,
    ) {
        val skippedRecords: Int get() = crcMismatches + truncatedRecords
    }

    /** Writes one user's packets in time order on a contiguous 20 ms decode timeline. */
    fun convert(inputs: Iterable<Path>, output: Path): Result {
        val packets = mutableListOf<RecordedPacket>()
        var crcMismatches = 0
        var truncatedRecords = 0
        var userId: Long? = null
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
                        is OpusPackReader.Record.Packet -> {
                            val packet = record.value
                            require(userId == null || userId == packet.userId) { "OpusPacks must contain one user's packets" }
                            require(packet.sessionMillis >= 0) { "Session time must be non-negative" }
                            userId = packet.userId
                            packets.add(packet)
                        }
                        OpusPackReader.Record.CrcMismatch -> crcMismatches++
                        OpusPackReader.Record.Truncated -> truncatedRecords++
                        null -> break
                    }
                }
            }
        }

        packets.sortBy { it.sessionMillis }
        Files.newOutputStream(output).buffered().use { stream ->
            OggOpusWriter(stream).use { writer ->
                packets.forEachIndexed { index, packet -> writer.append(packet.copy(sessionMillis = index * 20L)) }
            }
        }
        return Result(packets.size, crcMismatches, truncatedRecords, packets.firstOrNull()?.sessionMillis)
    }
}
