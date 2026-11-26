package net.kigawa.vorelis.spike

import java.nio.file.Files
import java.nio.file.Path
import net.kigawa.vorelis.audio.RecordedPacket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RotatingOpusPackWriterTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `rotates on the first packet at least 60 seconds into each user's segment`() {
        val packet = RecordedPacket(1, 42, 0, 0, 100, 0, byteArrayOf(1))

        RotatingOpusPackWriter(directory).use { writer ->
            assertEquals(46, writer.append(packet))
            assertEquals(46, writer.append(packet.copy(userId = 2, sessionMillis = 500)))
            assertEquals(41, writer.append(packet.copy(sequence = 1, sessionMillis = 60_099)))
            assertEquals(46, writer.append(packet.copy(sequence = 2, sessionMillis = 60_100)))
            assertEquals(41, writer.append(packet.copy(userId = 2, sequence = 1, sessionMillis = 60_101)))
            assertEquals(46, writer.append(packet.copy(userId = 2, sequence = 2, sessionMillis = 60_501)))
        }

        for (user in listOf("1", "2")) {
            val userDirectory = directory.resolve(user)
            assertEquals(87L, Files.size(userDirectory.resolve("000001.opuspack")))
            assertEquals(46L, Files.size(userDirectory.resolve("000002.opuspack")))
        }
    }
}
