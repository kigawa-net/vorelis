package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import net.kigawa.vorelis.ffmpeg.FfmpegMixer
import net.kigawa.vorelis.ffmpeg.RecordingTooLongException
import net.kigawa.vorelis.ffmpeg.RecordingTruncatedException
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus.COMPLETED
import net.kigawa.vorelis.persistence.RecordingStatus.FAILED
import net.kigawa.vorelis.persistence.RecordingStatus.PROCESSING
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.webhook.WebhookEvents
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

class MixAudioHandler internal constructor(
    private val findSession: (UUID) -> RecordingSession?,
    private val transitionToCompleted: (UUID, Boolean) -> Boolean,
    /** 戻り値はミックスが無音だったか。true なら文字起こしを投入しない。 */
    private val mixAndStore: suspend (RecordingSession) -> Boolean,
    private val onCompleted: (UUID) -> Unit,
    /** 恒久失敗（録音が長すぎる等）でセッションを FAILED にする。 */
    private val failSession: (UUID) -> Unit = {},
) : JobHandler {
    internal constructor(
        findSession: (UUID) -> RecordingSession?,
        transitionToCompleted: (UUID) -> Boolean,
        mixAndStore: suspend (RecordingSession) -> Unit,
    ) : this(findSession, { id, _ -> transitionToCompleted(id) }, { mixAndStore(it); false }, {})

    constructor(
        persistence: MariaDbPersistence,
        storage: S3SegmentStorage,
        sttEnabled: Boolean = false,
        sttPerTrack: Boolean = false,
        webhookEnabled: Boolean = false,
    ) : this(
        persistence.sessions::find,
        { id, silent -> persistence.completeMix(id, sttEnabled, sttPerTrack, silent) },
        { session -> mixAndStore(session, persistence, storage) },
        { id ->
            if (webhookEnabled) {
                persistence.jobs.enqueue(
                    JobTypes.SEND_WEBHOOK,
                    SendWebhookHandler.completedPayload(id),
                    SendWebhookHandler.idempotencyKey(WebhookEvents.RECORDING_COMPLETED, id),
                    sessionId = id,
                )
            }
        },
        { id -> persistence.sessions.transition(id, PROCESSING, FAILED) },
    )

    override val type = JobTypes.MIX_AUDIO

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val id = job.recordingSessionId()
        val session = findSession(id) ?: throw RecordingSessionNotFoundException()
        if (session.status == COMPLETED) {
            // A retry after a crash between completion and enqueue; the idempotency key makes this safe.
            onCompleted(id)
            return@withContext
        }
        check(session.status == PROCESSING) { "Recording session is not ready to mix" }

        val silent = try {
            mixAndStore(session)
        } catch (failure: RecordingTooLongException) {
            // PROCESSING のまま残すと UI では「処理中」に見え続けるため、恒久失敗は FAILED にする。
            failSession(id)
            throw failure
        } catch (failure: RecordingTruncatedException) {
            // 音声の欠落は再試行で直らない。短いミックスを保存せず FAILED にして気づけるようにする。
            failSession(id)
            throw failure
        }
        ensureActive()
        check(transitionToCompleted(id, silent) || findSession(id)?.status == COMPLETED) {
            "Recording session could not be completed"
        }
        onCompleted(id)
    }

    private companion object {
        val logger = LoggerFactory.getLogger(MixAudioHandler::class.java)

        @OptIn(ExperimentalPathApi::class)
        suspend fun mixAndStore(
            session: RecordingSession,
            persistence: MariaDbPersistence,
            storage: S3SegmentStorage,
        ): Boolean {
            val guild = checkNotNull(persistence.guilds.find(session.guildId))
            val channel = checkNotNull(persistence.channels.find(session.channelId))
            val key = ExportKey(guild.discordId, channel.discordId, session.id, "mixed.ogg")
            val segments = persistence.segments.listBySession(session.id)
            val users = segments.groupBy { it.userId }
            // バッファを一度だけ確保するために、最後のパケットの位置を渡す。
            val maxEndMillis = segments.maxOfOrNull { it.endMillis } ?: 0L

            val temp = Files.createTempDirectory("vorelis-mix-job-")
            AutoCloseable { temp.deleteRecursively() }.use {
                val packs = users.map { (userId, segments) ->
                    segments.mapIndexed { index, segment ->
                        coroutineContext.ensureActive()
                        val file = temp.resolve("$userId-$index.opuspack")
                        Files.write(file, storage.get(ObjectKey.parse(segment.objectKey)))
                    }
                }
                val output = temp.resolve("mixed.ogg")
                val result = runInterruptible { FfmpegMixer.mix(packs, output, maxEndMillis) }
                val bytes = Files.readAllBytes(output)
                coroutineContext.ensureActive()
                val storedBytes = storage.putIfAbsent(key, bytes, "audio/ogg")
                coroutineContext.ensureActive()
                persistence.exports.register(session.id, "ogg", key.toString(), storedBytes)
                logger.info("Mixed session {} (users={}, packets={}, silent={})", session.id, result.users, result.packets, result.silent)
                return result.silent
            }
        }
    }
}
