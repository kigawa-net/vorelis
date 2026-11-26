package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.SegmentMetadata
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import java.nio.file.NoSuchFileException
import java.util.UUID

class MissingSpooledSegmentException : Exception("Segment is missing from the spool and has no matching registration")

class UploadSegmentHandler(
    private val spool: LocalSpool,
    private val storage: S3SegmentStorage,
    private val persistence: MariaDbPersistence,
) : JobHandler {
    override val type = JobTypes.UPLOAD_SEGMENT

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val (payload, key, trackId) = try {
            val payload = Json.decodeFromJsonElement<Payload>(job.payload)
            val key = ObjectKey.parse(payload.objectKey)
            require(job.sessionId == null || job.sessionId == key.sessionId)
            val trackId = UUID.fromString(payload.trackId)
            require(trackId.toString().equals(payload.trackId, ignoreCase = true))
            require(payload.startMillis >= 0 && payload.endMillis >= payload.startMillis && payload.packetCount >= 0)
            Triple(payload, key, trackId)
        } catch (_: IllegalArgumentException) {
            throw InvalidJobPayloadException()
        }
        val track = persistence.tracks.find(trackId) ?: throw InvalidJobPayloadException()
        if (track.sessionId != key.sessionId || track.userId != key.userId) throw InvalidJobPayloadException()

        val seqNo = key.segment.toLong()
        val bytes = try {
            spool.read(key)
        } catch (_: NoSuchFileException) {
            val registered = persistence.segments.findObjectKey(key.sessionId, trackId, seqNo)
            if (registered != payload.objectKey) throw MissingSpooledSegmentException()
            return@withContext
        }
        ensureActive()
        storage.putIfAbsent(key, bytes)
        ensureActive()
        persistence.segments.register(
            SegmentMetadata(key.sessionId, trackId, seqNo, payload.objectKey,
                payload.packetCount, bytes.size.toLong(), payload.startMillis, payload.endMillis),
        )
        ensureActive()
        spool.delete(key)
    }

    @Serializable
    private data class Payload(
        val objectKey: String,
        val trackId: String,
        val startMillis: Long,
        val endMillis: Long,
        val packetCount: Long,
    )
}
