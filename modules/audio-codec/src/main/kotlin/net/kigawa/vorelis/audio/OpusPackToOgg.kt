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
        /**
         * 出力の i 番目の 20 ms フレームに対応するセッション時刻。
         * [preserveGaps] が false のときは話者の発話だけを詰めた密な音声になるため、
         * 転写結果の時刻をセッション時刻へ戻すのに使う。空のときは恒等写像とみなす。
         */
        val denseToSessionMillis: List<Long> = emptyList(),
    ) {
        val skippedRecords: Int get() = crcMismatches + truncatedRecords
    }

    /**
     * Writes one user's packets in time order.
     *
     * By default the output is a contiguous 20 ms decode timeline; gaps and missing packets are
     * removed. Set [preserveGaps] to insert 20 ms silence packets so that each packet keeps its
     * `sessionMillis` position. The mixer needs this to keep speakers aligned when one speaker
     * stops talking for a while.
     */
    fun convert(inputs: Iterable<Path>, output: Path, preserveGaps: Boolean = false): Result {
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
        val denseToSessionMillis = ArrayList<Long>(packets.size)
        Files.newOutputStream(output).buffered().use { stream ->
            OggOpusWriter(stream).use { writer ->
                if (!preserveGaps) {
                    packets.forEachIndexed { index, packet ->
                        writer.append(packet.copy(sessionMillis = index * 20L))
                        denseToSessionMillis += packet.sessionMillis
                    }
                } else {
                    var nextMillis = packets.firstOrNull()?.sessionMillis ?: 0L
                    for (packet in packets) {
                        val atMillis = maxOf(packet.sessionMillis, nextMillis)
                        var silenceMillis = nextMillis
                        while (silenceMillis < atMillis) {
                            writer.append(packet.copy(sessionMillis = silenceMillis, payload = SILENCE_PACKET))
                            denseToSessionMillis += silenceMillis
                            silenceMillis += PACKET_MILLIS
                        }
                        writer.append(packet.copy(sessionMillis = atMillis))
                        denseToSessionMillis += atMillis
                        nextMillis = atMillis + PACKET_MILLIS
                    }
                }
            }
        }
        return Result(packets.size, crcMismatches, truncatedRecords, packets.firstOrNull()?.sessionMillis, denseToSessionMillis)
    }

    private const val PACKET_MILLIS = 20L

    // A 20 ms Opus comfort-noise packet; libopus emits this shape for silence.
    private val SILENCE_PACKET = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte())
}
