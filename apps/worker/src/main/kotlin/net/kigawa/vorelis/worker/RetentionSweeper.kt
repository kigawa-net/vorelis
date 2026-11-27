package net.kigawa.vorelis.worker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.JobQueue
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.RecordingDeletionRepository
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Periodically queues DELETE_RECORDING for completed recordings older than the retention period.
 * Runs on its own coroutine next to the worker loop. Designed for a single sweeper instance; the
 * per-session idempotency key keeps repeated sweeps from queueing a session twice.
 */
class RetentionSweeper(
    private val deletions: RecordingDeletionRepository,
    private val jobs: JobQueue,
    private val config: RetentionConfig,
    private val clock: Clock = Clock.systemUTC(),
    private val batchSize: Int = 100,
) {
    private val logger = LoggerFactory.getLogger(RetentionSweeper::class.java)
    private val stopRequested = CompletableDeferred<Unit>()

    fun requestShutdown() {
        stopRequested.complete(Unit)
    }

    /** Queues deletion for each expired recording and returns how many were found. */
    fun sweepOnce(now: Instant = clock.instant()): Int {
        if (!config.enabled) return 0
        val cutoff = now.minus(Duration.ofDays(config.days.toLong()))
        val expired = deletions.findExpired(cutoff, batchSize)
        for (recording in expired) {
            val sessionId: UUID = recording.sessionId
            jobs.enqueue(
                JobTypes.DELETE_RECORDING,
                buildJsonObject {
                    put("sessionId", sessionId.toString())
                    put("source", DeleteRecordingHandler.SOURCE_RETENTION)
                },
                JobTypes.deleteRecordingKey(sessionId),
                sessionId = sessionId,
                // A permanently failed deletion is retried on the next sweep instead of staying stuck.
                reviveFailed = true,
            )
        }
        return expired.size
    }

    suspend fun run() {
        if (!config.enabled) return
        logger.info("Retention sweeper started")
        while (!stopRequested.isCompleted) {
            try {
                withContext(Dispatchers.IO) { sweepOnce() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Retention sweep failed ({})", failure.javaClass.simpleName)
            }
            withTimeoutOrNull(config.sweepInterval.toMillis()) { stopRequested.await() }
        }
    }
}
