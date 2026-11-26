package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import java.nio.file.NoSuchFileException

class UploadSegmentHandler(
    private val spool: LocalSpool,
    private val storage: S3SegmentStorage,
) : JobHandler {
    override val type = JobTypes.UPLOAD_SEGMENT

    override suspend fun handle(job: Job): Unit = withContext(Dispatchers.IO) {
        val key = try {
            ObjectKey.parse(Json.decodeFromJsonElement<Payload>(job.payload).objectKey)
        } catch (_: IllegalArgumentException) {
            throw InvalidJobPayloadException()
        }
        val bytes = try {
            spool.read(key)
        } catch (_: NoSuchFileException) {
            return@withContext
        }
        ensureActive()
        storage.putIfAbsent(key, bytes)
        ensureActive()
        spool.delete(key)
    }

    @Serializable
    private data class Payload(val objectKey: String)
}
