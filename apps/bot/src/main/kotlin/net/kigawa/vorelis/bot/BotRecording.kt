package net.kigawa.vorelis.bot

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.local.LocalSpool
import java.time.Instant
import java.util.UUID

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
): RecordingRun {
    val guild = persistence.guilds.upsert(guildId, guildName)
    val channel = persistence.channels.upsert(guild.id, channelId, channelName)
    val session = persistence.sessions.create(guild.id, channel.id)
    val recorder = SegmentRecorder(guildId, channelId, session.id, segmentMillis, consent) { segment ->
        val track = persistence.tracks.upsert(session.id, segment.key.userId, segment.ssrc)
        spoolAndEnqueue(segment, spool, track.id, metrics) { idempotencyKey, payload ->
            persistence.jobs.enqueue(JobTypes.UPLOAD_SEGMENT, payload, idempotencyKey, sessionId = session.id)
        }
    }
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
