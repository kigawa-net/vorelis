package net.kigawa.vorelis.worker

import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.ffmpeg.RecordingTooLongException
import net.kigawa.vorelis.ffmpeg.RecordingTruncatedException
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MixAudioHandlerTest {
    @Test
    fun `a recording that is too long marks the session failed instead of leaving it processing`() {
        val sessionId = UUID.randomUUID()
        val session = RecordingSession(
            id = sessionId,
            guildId = UUID.randomUUID(),
            channelId = UUID.randomUUID(),
            status = RecordingStatus.PROCESSING,
            createdAt = Instant.now(),
            startedAt = Instant.now(),
            endedAt = Instant.now(),
        )
        var failedSession: UUID? = null
        val handler = MixAudioHandler(
            findSession = { id -> session.takeIf { it.id == id } },
            transitionToCompleted = { _, _ -> false },
            mixAndStore = { throw RecordingTooLongException("too long") },
            onCompleted = {},
            failSession = { failedSession = it },
        )
        val job = Job(
            id = UUID.randomUUID(),
            type = JobTypes.MIX_AUDIO,
            payload = buildJsonObject { put("sessionId", sessionId.toString()) },
            idempotencyKey = "MIX_AUDIO:$sessionId",
            status = JobStatus.RUNNING,
            runAt = Instant.EPOCH,
            owner = "test",
            leaseUntil = Instant.now().plusSeconds(60),
            attempts = 1,
            maxAttempts = 3,
            lastError = null,
            sessionId = sessionId,
        )

        assertThrows(RecordingTooLongException::class.java) {
            runBlocking { handler.handle(job) }
        }
        assertEquals(sessionId, failedSession)
    }

    @Test
    fun `a truncated mix marks the session failed instead of storing an incomplete recording`() {
        val sessionId = UUID.randomUUID()
        val session = RecordingSession(
            id = sessionId,
            guildId = UUID.randomUUID(),
            channelId = UUID.randomUUID(),
            status = RecordingStatus.PROCESSING,
            createdAt = Instant.now(),
            startedAt = Instant.now(),
            endedAt = Instant.now(),
        )
        var failedSession: UUID? = null
        val handler = MixAudioHandler(
            findSession = { id -> session.takeIf { it.id == id } },
            transitionToCompleted = { _, _ -> false },
            mixAndStore = { throw RecordingTruncatedException("shorter than the recording") },
            onCompleted = {},
            failSession = { failedSession = it },
        )
        val job = Job(
            id = UUID.randomUUID(),
            type = JobTypes.MIX_AUDIO,
            payload = buildJsonObject { put("sessionId", sessionId.toString()) },
            idempotencyKey = "MIX_AUDIO:$sessionId",
            status = JobStatus.RUNNING,
            runAt = Instant.EPOCH,
            owner = "test",
            leaseUntil = Instant.now().plusSeconds(60),
            attempts = 1,
            maxAttempts = 3,
            lastError = null,
            sessionId = sessionId,
        )

        assertThrows(RecordingTruncatedException::class.java) {
            runBlocking { handler.handle(job) }
        }
        assertEquals(sessionId, failedSession)
    }
}
