package net.kigawa.vorelis.bot

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.local.LocalSpool
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Gap reason for audio missed while the bot's voice connection was down. */
internal const val VOICE_DISCONNECTED_GAP = "voice.disconnected"

internal fun prepareRecording(
    persistence: MariaDbPersistence,
    spool: LocalSpool,
    guildId: ULong,
    guildName: String,
    channelId: ULong,
    channelName: String,
    segmentMillis: Long,
    consent: ConsentGate,
    metrics: BotMetrics = BotMetrics(),
    reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    gapMinMillis: Long = DEFAULT_GAP_MIN_MILLIS,
    sinkCapacity: Int = AsyncSegmentSink.DEFAULT_CAPACITY,
    tracer: Tracer = OpenTelemetry.noop().getTracer("vorelis-bot"),
    /** Resolves the speaker's Discord display name when their track is first seen. */
    displayNameFor: (ULong) -> String? = { null },
): RecordingRun {
    val guild = persistence.guilds.upsert(guildId, guildName)
    val channel = persistence.channels.upsert(guild.id, channelId, channelName)
    val session = persistence.sessions.create(guild.id, channel.id)
    // One upsert per speaker stream, shared by packet-gap recording and segment publishing.
    val tracks = ConcurrentHashMap<Pair<ULong, UInt>, UUID>()
    fun trackFor(userId: ULong, ssrc: UInt): UUID =
        tracks.getOrPut(userId to ssrc) {
            persistence.tracks.upsert(session.id, userId, ssrc, displayNameFor(userId)).id
        }
    val gapSink = object : PacketGapSink {
        override fun trackFor(userId: ULong, ssrc: UInt) = trackFor(userId, ssrc)
        override fun record(trackId: UUID, startMillis: Long, endMillis: Long) {
            persistence.gaps.recordTrackGap(session.id, trackId, startMillis, endMillis, PACKET_LOSS_GAP)
        }
    }
    // Reports the newest sequence per track so the web live page can tell receiving tracks apart
    // from stalled ones. Throttled and failure-isolated so a slow database never stalls ingestion.
    val progress = ThrottledSequenceProgress(write = { trackId, seqNo ->
        persistence.tracks.updateLastSequence(trackId, seqNo)
    })
    val recorder = SegmentRecorder(
        guildId, channelId, session.id, segmentMillis, consent, gapSink, gapMinMillis, progress,
        AsyncSegmentSink({ segment ->
            tracer.traceSegmentWrite(segment) {
                val trackId = trackFor(segment.key.userId, segment.ssrc)
                spoolAndEnqueue(segment, spool, trackId, metrics) { idempotencyKey, payload ->
                    persistence.jobs.enqueue(JobTypes.UPLOAD_SEGMENT, payload, idempotencyKey, sessionId = session.id)
                }
            }
        }, sinkCapacity, { _, failure ->
            LoggerFactory.getLogger("net.kigawa.vorelis.bot.BotRecording")
                .error("Could not store a segment ({})", failure.javaClass.simpleName)
            metrics.segmentSkipped()
        }),
    )
    val recordGap = { startMillis: Long, endMillis: Long ->
        persistence.gaps.recordSessionGap(session.id, startMillis, endMillis, VOICE_DISCONNECTED_GAP)
        Unit
    }
    return RecordingRun(session.id, recorder, metrics, reconnectPolicy, recordGap) { expected, next ->
        when {
            next == RecordingStatus.RECORDING && expected == RecordingStatus.CONNECTING ->
                persistence.startRecording(session.id, Instant.now())
            next == RecordingStatus.FINALIZING ->
                persistence.finalizeRecording(session.id, Instant.now(), maxAttempts = 12, from = expected)
            else -> persistence.sessions.transition(session.id, expected, next)
        }
    }
}

internal fun spoolAndEnqueue(
    segment: RecordedSegment,
    spool: LocalSpool,
    trackId: UUID,
    metrics: BotMetrics,
    enqueue: (String, JsonObject) -> Unit,
) {
    val key = segment.key.toString()
    spool.write(segment.key, segment.bytes)
    metrics.spooled(segment.bytes.size)
    val payload = buildJsonObject {
        put("objectKey", key)
        put("trackId", trackId.toString())
        put("startMillis", segment.startMillis)
        put("endMillis", segment.endMillis)
        put("packetCount", segment.packetCount)
    }
    enqueue("${JobTypes.UPLOAD_SEGMENT}:$key", payload)
}

internal fun spoolAndEnqueue(
    segment: RecordedSegment,
    spool: LocalSpool,
    trackId: UUID,
    enqueue: (String, JsonObject) -> Unit,
) = spoolAndEnqueue(segment, spool, trackId, BotMetrics(), enqueue)

/** One "segment.write" span per finalized segment; only size attributes, no Discord or user IDs. */
internal fun Tracer.traceSegmentWrite(segment: RecordedSegment, write: () -> Unit) {
    val span = spanBuilder("segment.write").setNoParent()
        .setAttribute("bytes", segment.bytes.size.toLong())
        .setAttribute("packets", segment.packetCount)
        .startSpan()
    try {
        write()
    } catch (failure: Exception) {
        span.setStatus(StatusCode.ERROR)
        throw failure
    } finally {
        span.end()
    }
}
