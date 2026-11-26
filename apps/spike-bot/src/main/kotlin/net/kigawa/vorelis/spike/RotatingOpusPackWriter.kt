package net.kigawa.vorelis.spike

import java.io.Closeable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale
import net.kigawa.vorelis.audio.OpusPackFormat
import net.kigawa.vorelis.audio.OpusPackWriter
import net.kigawa.vorelis.audio.RecordedPacket

internal class RotatingOpusPackWriter(private val sessionDirectory: Path) : Closeable {
    private data class Segment(val number: Int, val startedAtMillis: Long, val writer: OpusPackWriter)

    private val segments = mutableMapOf<Long, Segment>()

    fun append(packet: RecordedPacket): Int {
        val current = segments[packet.userId]
        if (current != null && packet.sessionMillis - current.startedAtMillis < 60_000) {
            return current.writer.append(packet)
        }

        current?.writer?.close()
        val userDirectory = Files.createDirectories(sessionDirectory.resolve(packet.userId.toULong().toString()))
        val number = (current?.number ?: 0) + 1
        val file = userDirectory.resolve(String.format(Locale.ROOT, "%06d.opuspack", number))
        val output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).buffered()
        val writer = try {
            OpusPackWriter(output)
        } catch (failure: IOException) {
            try {
                output.close()
            } catch (closeFailure: IOException) {
                failure.addSuppressed(closeFailure)
            }
            throw failure
        }
        segments[packet.userId] = Segment(number, packet.sessionMillis, writer)
        return OpusPackFormat.FILE_HEADER_BYTES + writer.append(packet)
    }

    override fun close() {
        var failure: IOException? = null
        for (segment in segments.values) {
            try {
                segment.writer.close()
            } catch (error: IOException) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        segments.clear()
        failure?.let { throw it }
    }
}
