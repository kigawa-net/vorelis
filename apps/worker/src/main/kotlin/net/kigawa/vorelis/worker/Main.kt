package net.kigawa.vorelis.worker

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.metrics.MetricsServer
import net.kigawa.vorelis.metrics.MetricsServerConfig
import net.kigawa.vorelis.metrics.newPrometheusRegistry
import net.kigawa.vorelis.observability.Tracing
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.summarization.OpenAiCompatibleChatClient
import net.kigawa.vorelis.summarization.SummaryGenerator
import net.kigawa.vorelis.transcription.OpenAiCompatibleTranscriber
import net.kigawa.vorelis.webhook.WebhookSender
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

fun main() {
    val logger = LoggerFactory.getLogger("net.kigawa.vorelis.worker.Main")
    val stopped = CountDownLatch(1)
    val runtime = Runtime.getRuntime()
    var shutdownHook: Thread? = null
    var exitCode = 0
    try {
        val config = WorkerConfig.fromEnvironment()
        val registry = newPrometheusRegistry()
        val metrics = WorkerMetrics(registry)
        MetricsServerConfig.fromEnvironment()?.let { MetricsServer(registry, it.token, it.port) }.use {
        Tracing.fromEnvironment("vorelis-worker").use { tracing ->
        MariaDbPersistence.open(config.database).use { persistence ->
            metrics.registerPendingJobs { persistence.jobs.countPending() }
            metrics.registerStaleRunningJobs { persistence.jobs.countStaleRunning(Duration.ofMinutes(60)) }
            metrics.registerStuckProcessing { persistence.sessions.countStuckProcessing() }
            metrics.registerSilentSessions { persistence.sessions.countSilentSessions() }
            metrics.registerIncompleteSessions { persistence.sessions.countIncompleteSessions() }
            metrics.registerOrphanedSessions {
                persistence.sessions.countOrphanedSessions(
                    setOf(RecordingStatus.RECORDING, RecordingStatus.RECONNECTING, RecordingStatus.CONNECTING),
                    Instant.now(),
                )
            }
            S3SegmentStorage.open(config.storage).use { storage ->
                val stt = config.transcription
                stt?.let(::OpenAiCompatibleTranscriber).use { transcriber ->
                    val llm = config.llm
                    llm?.let(::OpenAiCompatibleChatClient).use { chat ->
                    config.webhook?.let(::WebhookSender).use { webhookSender ->
                        val spool = LocalSpool(config.spoolDir)
                        val handlers = buildList {
                            add(UploadSegmentHandler(spool, storage, persistence, liveTranscribe = config.sttLiveEnabled))
                            add(FinalizeRecordingHandler(persistence.sessions, persistence.jobs))
                            add(MixAudioHandler(persistence, storage, sttEnabled = transcriber != null, sttPerTrack = config.sttPerTrack, webhookEnabled = webhookSender != null))
                            if (transcriber != null && stt != null) {
                                add(TranscribeAudioHandler(persistence, storage, transcriber, stt.model, stt.language, config.summaryEnabled))
                                if (config.sttLiveEnabled) {
                                    add(TranscribeSegmentHandler(persistence, storage, transcriber, stt.model, stt.language, config.summaryLiveEnabled))
                                }
                            }
                            if (chat != null && llm != null) {
                                add(GenerateSummaryHandler(persistence, SummaryGenerator(chat, llm.maxInputChars)))
                            }
                            add(DeleteRecordingHandler(spool, storage, persistence, webhookEnabled = webhookSender != null))
                            if (webhookSender != null) add(SendWebhookHandler(persistence, webhookSender))
                        }
                        val loop = WorkerLoop(persistence.jobs, handlers, config.loop, metrics, tracing.tracer)
                        val sweeper = RetentionSweeper(persistence.recordingDeletions, persistence.jobs, config.retention)
                        val shutdown = Thread({
                            loop.requestShutdown()
                            sweeper.requestShutdown()
                            if (!stopped.await(config.loop.shutdownTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                                logger.warn("Worker did not stop within the shutdown timeout")
                            }
                        }, "vorelis-worker-shutdown")
                        runtime.addShutdownHook(shutdown)
                        shutdownHook = shutdown
                        logger.info("Worker started")
                        runBlocking {
                            coroutineScope {
                                launch { sweeper.run() }
                                loop.run()
                            }
                        }
                    }
                    }
                }
            }
        }
        }
        }
    } catch (failure: Exception) {
        logger.error("Worker stopped due to an error ({})", failure.javaClass.simpleName)
        exitCode = 1
    } finally {
        stopped.countDown()
        shutdownHook?.let {
            try {
                runtime.removeShutdownHook(it)
            } catch (_: IllegalStateException) {
                // The JVM is already executing its shutdown hooks.
            }
        }
    }
    if (exitCode != 0) exitProcess(exitCode)
}
