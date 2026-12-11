package net.kigawa.vorelis.worker

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.summarization.ChatException
import net.kigawa.vorelis.webhook.WebhookException
import net.kigawa.vorelis.transcription.TranscriptionException
import org.slf4j.LoggerFactory
import kotlinx.coroutines.Job as CoroutineJob

class WorkerLoop(
    private val queue: JobLeaseQueue,
    handlers: Collection<JobHandler>,
    private val config: WorkerLoopConfig,
    private val metrics: WorkerMetrics = WorkerMetrics(),
    private val tracer: Tracer = OpenTelemetry.noop().getTracer("vorelis-worker"),
) {
    private val logger = LoggerFactory.getLogger(WorkerLoop::class.java)
    private val handlersByType = handlers.associateBy { it.type }
    private val stopRequested = CompletableDeferred<Unit>()
    private val heartbeatMillis = config.leaseDuration.toMillis() / 3

    init {
        require(handlersByType.size == handlers.size) { "Duplicate job handler type" }
    }

    fun requestShutdown() {
        stopRequested.complete(Unit)
    }

    suspend fun run(): Unit = coroutineScope {
        val consumer = launch { consume() }
        stopRequested.await()
        val drained = withTimeoutOrNull(config.shutdownTimeout.toMillis()) { consumer.join() }
        if (drained == null) {
            logger.warn("Worker shutdown timed out. Cancelling unfinished jobs")
            consumer.cancel()
        }
    }

    private suspend fun consume(): Unit = coroutineScope {
        val active = mutableSetOf<CoroutineJob>()
        val finished = Channel<Unit>(Channel.CONFLATED)

        suspend fun waitForWork() {
            select<Unit> {
                stopRequested.onAwait { }
                finished.onReceive { }
            }
        }

        while (!stopRequested.isCompleted) {
            active.removeAll { it.isCompleted }
            val limit = minOf(config.claimLimit, config.parallelism - active.size)
            if (limit == 0) {
                waitForWork()
                continue
            }

            val claimed = try {
                withContext(Dispatchers.IO) {
                    if (stopRequested.isCompleted) emptyList()
                    else queue.claim(config.owner, config.leaseDuration, limit)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.warn("Job claim failed ({})", failure.javaClass.simpleName)
                emptyList()
            }
            if (claimed.isEmpty()) {
                withTimeoutOrNull(config.pollInterval.toMillis()) { stopRequested.await() }
                continue
            }

            // A claim that was already in progress at shutdown is part of the drain.
            for (job in claimed) {
                val task = launch(Dispatchers.Default) { process(job) }
                active.add(task)
                task.invokeOnCompletion { finished.trySend(Unit) }
            }
        }
    }

    /** One span per job run. job.type is a fixed enum-like set; the job id is deliberately not recorded. */
    private suspend fun process(job: Job) {
        val span = tracer.spanBuilder("job ${job.type}").setNoParent()
            .setAttribute("job.type", job.type)
            .setAttribute("job.attempt", job.attempts.toLong())
            .startSpan()
        var outcome = "failure"
        try {
            outcome = runJob(job)
        } finally {
            // A cancelled run (shutdown or lost lease) is reported as a failure.
            span.setAttribute("outcome", outcome)
            if (outcome != "success") span.setStatus(StatusCode.ERROR)
            span.end()
        }
    }

    private suspend fun runJob(job: Job): String {
        val handler = handlersByType[job.type]
        if (handler == null) {
            metrics.jobFinished(job.type, success = false, durationNanos = 0)
            recordResult(job, "Unsupported job type", permanent = true)
            return "permanent_failure"
        }

        // Keep the heartbeat until the handler exits, then wait for any in-flight renewal
        // before attempting to write the result.
        return coroutineScope {
            val processing = currentCoroutineContext().job
            val handlerFinished = CompletableDeferred<Unit>()
            val heartbeat = launch(Dispatchers.IO) {
                while (withTimeoutOrNull(heartbeatMillis) { handlerFinished.await() } == null) {
                    if (handlerFinished.isCompleted) break
                    val renewed = try {
                        queue.renewLease(job, config.leaseDuration)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        logger.warn("Lease renewal failed for job {} ({})", job.id, failure.javaClass.simpleName)
                        processing.cancel()
                        return@launch
                    }
                    if (!renewed) {
                        logger.warn("Lost lease for job {}", job.id)
                        metrics.jobLeaseLost(job.type)
                        processing.cancel()
                        return@launch
                    }
                }
            }

            var error: String? = null
            var permanent = false
            val startedAt = System.nanoTime()
            try {
                handler.handle(job)
            } catch (_: InvalidJobPayloadException) {
                error = "Invalid job payload"
                permanent = true
            } catch (_: RecordingSessionNotFoundException) {
                error = "Recording session not found"
                permanent = true
            } catch (failure: MissingSpooledSegmentException) {
                error = failure.message
                permanent = true
            } catch (failure: net.kigawa.vorelis.ffmpeg.RecordingTooLongException) {
                error = failure.message
                permanent = true
            } catch (failure: net.kigawa.vorelis.ffmpeg.RecordingTruncatedException) {
                error = failure.message
                permanent = true
            } catch (failure: TranscriptionException) {
                currentCoroutineContext().ensureActive()
                error = "STT request failed (HTTP status ${failure.status ?: "unavailable"})"
                permanent = failure.isConfigurationError
            } catch (failure: ChatException) {
                currentCoroutineContext().ensureActive()
                error = failure.message
                permanent = failure.isConfigurationError
            } catch (failure: WebhookException) {
                currentCoroutineContext().ensureActive()
                error = failure.message
                permanent = failure.isConfigurationError
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                // DB の last_error には例外の種類だけを残す（メッセージにはパスや URL が入り得るため）。
                // 原因の切り分け用に、メッセージは debug ログにだけ出す。
                error = "Job handler failed (${failure.javaClass.simpleName})"
                logger.debug("Job {} failed: {}", job.id, failure.message)
            } finally {
                handlerFinished.complete(Unit)
            }
            metrics.jobFinished(job.type, error == null, System.nanoTime() - startedAt)
            heartbeat.join()
            recordResult(job, error, permanent)
            when {
                error == null -> "success"
                permanent -> "permanent_failure"
                else -> "failure"
            }
        }
    }

    private suspend fun recordResult(job: Job, error: String?, permanent: Boolean) {
        if (permanent) metrics.jobPermanentlyFailed(job.type)
        try {
            withContext(Dispatchers.IO) {
                ensureActive()
                val updated = when {
                    error == null -> queue.complete(job)
                    permanent -> queue.failPermanently(job, error)
                    else -> queue.fail(job, error)
                }
                if (!updated) {
                    logger.warn("Could not record result for job {} because its lease is no longer active", job.id)
                } else if (error != null) {
                    logger.warn("Job {}: {}", job.id, error)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn("Could not record result for job {} ({})", job.id, failure.javaClass.simpleName)
        }
    }
}
