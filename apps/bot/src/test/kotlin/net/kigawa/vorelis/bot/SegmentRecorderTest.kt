package net.kigawa.vorelis.bot

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.audio.OpusPackReader
import net.kigawa.vorelis.audio.RecordedPacket
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

class SegmentRecorderTest {
    private val sessionId = UUID.randomUUID()
    private val segments = mutableListOf<RecordedSegment>()
    private val recorder = SegmentRecorder(1u, 2u, sessionId, 60_000) { segments.add(it) }

    @Test
    fun `20 ms packets rotate at 60 seconds and leave a partial segment to flush`(@TempDir root: Path) {
        val spool = LocalSpool(root)
        val trackId = UUID.randomUUID()
        val uploads = mutableListOf<Pair<String, JsonObject>>()
        val recorder = SegmentRecorder(1u, 2u, sessionId, 60_000) { segment ->
            spoolAndEnqueue(segment, spool, trackId) { key, payload ->
                assertArrayEquals(segment.bytes, Files.readAllBytes(root.resolve(segment.key.toString())))
                uploads.add(key to payload)
            }
            segments.add(segment)
        }
        repeat(3000) { recorder.append(packet(it * 20L)) }
        assertTrue(segments.isEmpty())
        recorder.append(packet(60_000))
        val first = segments.single()
        assertEquals(ObjectKey(1u, 2u, sessionId, 3u, 1), first.key)
        assertEquals(0L, first.startMillis)
        assertEquals(59_980L, first.endMillis)
        assertEquals(3000L, first.packetCount)
        OpusPackReader(first.bytes.inputStream()).use { reader ->
            repeat(3000) { assertEquals(it * 20L, (reader.read() as OpusPackReader.Record.Packet).value.sessionMillis) }
            assertEquals(null, reader.read())
        }

        recorder.append(packet(60_020))
        recorder.flush()
        recorder.flush()
        val second = segments[1]
        assertEquals(2, segments.size)
        assertEquals(first.key.copy(segment = 2), second.key)
        assertEquals(60_000L, second.startMillis)
        assertEquals(60_020L, second.endMillis)
        assertEquals(2L, second.packetCount)
        assertEquals(
            listOf(
                upload(first.key, trackId, 0, 59_980, 3000),
                upload(second.key, trackId, 60_000, 60_020, 2),
            ),
            uploads,
        )
    }

    @Test
    fun `streams have separate packs and SSRC changes share the user key sequence`() {
        recorder.append(packet(100, ssrc = 1))
        recorder.append(packet(120, ssrc = -1))
        recorder.append(packet(140, userId = 4))
        recorder.flush()

        assertEquals(listOf(1, 2, 1), segments.map { it.key.segment })
        assertEquals(listOf(1u, UInt.MAX_VALUE, 1u), segments.map { it.ssrc })
        assertEquals(listOf(1L, 1L, 1L), segments.map { it.packetCount })
        assertEquals(listOf(100L, 120L, 140L), segments.map { it.startMillis })
    }

    @Test
    fun `spool failure prevents enqueue`(@TempDir root: Path) {
        val spool = LocalSpool(root)
        val trackId = UUID.randomUUID()
        val key = ObjectKey(1u, 2u, sessionId, 3u, 1)
        val recorder = SegmentRecorder(1u, 2u, sessionId, 60_000) { segment ->
            spoolAndEnqueue(segment, spool, trackId) { _, _ -> error("Enqueued an unwritten segment") }
        }
        Files.createDirectories(root.resolve(key.toString()))
        recorder.append(packet(0))
        assertThrows<IOException> { recorder.flush() }
    }

    private fun upload(key: ObjectKey, trackId: UUID, start: Long, end: Long, count: Long) =
        "UPLOAD_SEGMENT:$key" to buildJsonObject {
            put("objectKey", key.toString())
            put("trackId", trackId.toString())
            put("startMillis", start)
            put("endMillis", end)
            put("packetCount", count)
        }
}

internal fun packet(millis: Long, userId: Long = 3, ssrc: Int = 1) = RecordedPacket(
    userId, ssrc, (millis / 20).toInt() and 0xffff, (millis * 48).toInt(),
    millis, millis * 1_000_000, byteArrayOf(1, 2, 3),
)
