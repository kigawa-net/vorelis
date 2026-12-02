package net.kigawa.vorelis.storage.s3

import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.DeleteObjectRequest
import aws.sdk.kotlin.services.s3.model.GetObjectRequest
import aws.sdk.kotlin.services.s3.model.HeadBucketRequest
import aws.sdk.kotlin.services.s3.model.HeadObjectRequest
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.sdk.kotlin.services.s3.presigners.presignGetObject
import aws.smithy.kotlin.runtime.auth.awscredentials.CredentialsProvider
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.content.toByteArray
import aws.smithy.kotlin.runtime.content.toInputStream
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.response.HttpResponse
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.CancellationException
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import java.io.IOException
import java.time.Duration
import kotlin.time.toKotlinDuration

class S3StorageException(val operation: String, val key: ObjectKey, cause: Exception) :
    IOException("S3 $operation failed for $key", cause)

class S3ExportStorageException(val operation: String, val key: ExportKey, cause: Exception) :
    IOException("S3 $operation failed for $key", cause)

class S3SegmentStorage internal constructor(
    private val client: S3Client,
    private val bucket: String,
) : AutoCloseable {
    /** Verifies the bucket exists and the credentials may access it (`HeadBucket`); writes nothing. */
    suspend fun checkBucket() {
        client.headBucket(HeadBucketRequest { bucket = this@S3SegmentStorage.bucket })
    }

    suspend fun put(key: ObjectKey, bytes: ByteArray, contentType: String = DEFAULT_CONTENT_TYPE) =
        perform("put", key) {
            upload(key.toString(), bytes, contentType, ifNoneMatch = null)
        }

    suspend fun put(key: ExportKey, bytes: ByteArray, contentType: String = DEFAULT_CONTENT_TYPE) =
        perform({ S3ExportStorageException("put", key, it) }) {
            upload(key.toString(), bytes, contentType, ifNoneMatch = null)
        }

    suspend fun putIfAbsent(key: ObjectKey, bytes: ByteArray, contentType: String = DEFAULT_CONTENT_TYPE): Unit =
        perform("putIfAbsent", key) {
            uploadIfAbsent(key.toString(), bytes, contentType)
        }

    /** Returns the size of the stored object, including when a previous attempt already wrote it. */
    suspend fun putIfAbsent(key: ExportKey, bytes: ByteArray, contentType: String = DEFAULT_CONTENT_TYPE): Long =
        perform({ S3ExportStorageException("putIfAbsent", key, it) }) {
            if (uploadIfAbsent(key.toString(), bytes, contentType)) {
                bytes.size.toLong()
            } else {
                val request = HeadObjectRequest {
                    bucket = this@S3SegmentStorage.bucket
                    this.key = key.toString()
                }
                checkNotNull(client.headObject(request).contentLength)
            }
        }

    suspend fun get(key: ObjectKey): ByteArray = perform("get", key) {
        download(key.toString())
    }

    suspend fun get(key: ExportKey): ByteArray =
        perform({ S3ExportStorageException("get", key, it) }) {
            download(key.toString())
        }

    /** Content length of a stored export, used to answer HTTP Range requests without downloading it. */
    suspend fun size(key: ExportKey): Long =
        perform({ S3ExportStorageException("size", key, it) }) {
            val request = HeadObjectRequest {
                bucket = this@S3SegmentStorage.bucket
                this.key = key.toString()
            }
            checkNotNull(client.headObject(request).contentLength) { "Missing content length for $key" }
        }

    /**
     * Streams the inclusive byte range of a stored export to [sink] in chunks instead of buffering it in memory.
     * Used for long recordings, where a whole-object byte array can approach the process memory limit.
     */
    suspend fun stream(
        key: ExportKey,
        firstByte: Long,
        lastByte: Long,
        chunkSize: Int = 64 * 1024,
        sink: suspend (ByteArray) -> Unit,
    ) = perform({ S3ExportStorageException("stream", key, it) }) {
        require(firstByte >= 0 && lastByte >= firstByte && chunkSize > 0) {
            "Invalid stream range $firstByte-$lastByte (chunk $chunkSize)"
        }
        val request = GetObjectRequest {
            bucket = this@S3SegmentStorage.bucket
            this.key = key.toString()
            range = "bytes=$firstByte-$lastByte"
        }
        client.getObject(request) { response ->
            checkNotNull(response.body) { "Missing S3 response body" }.toInputStream().use { input ->
                val buffer = ByteArray(chunkSize)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) sink(buffer.copyOf(read))
                }
            }
        }
    }

    /** Reads the inclusive byte range of a stored export. */
    suspend fun getRange(key: ExportKey, firstByte: Long, lastByte: Long): ByteArray =
        perform({ S3ExportStorageException("getRange", key, it) }) {
            require(firstByte >= 0 && lastByte >= firstByte) { "Invalid byte range $firstByte-$lastByte" }
            val request = GetObjectRequest {
                bucket = this@S3SegmentStorage.bucket
                this.key = key.toString()
                range = "bytes=$firstByte-$lastByte"
            }
            client.getObject(request) { response ->
                checkNotNull(response.body) { "Missing S3 response body" }.toByteArray()
            }
        }

    suspend fun exists(key: ObjectKey): Boolean = perform("exists", key) {
        try {
            val request = HeadObjectRequest {
                bucket = this@S3SegmentStorage.bucket
                this.key = key.toString()
            }
            client.headObject(request)
            true
        } catch (failure: S3Exception) {
            if (failure.sdkErrorMetadata.errorCode == "NoSuchBucket" || failure.status != HttpStatusCode.NotFound) {
                throw failure
            }
            false
        }
    }

    suspend fun delete(key: ObjectKey): Unit = perform("delete", key) {
        val request = DeleteObjectRequest {
            bucket = this@S3SegmentStorage.bucket
            this.key = key.toString()
        }
        client.deleteObject(request)
    }

    /** Deleting an absent object succeeds, so repeated deletes are safe. */
    suspend fun delete(key: ExportKey): Unit = perform({ S3ExportStorageException("delete", key, it) }) {
        val request = DeleteObjectRequest {
            bucket = this@S3SegmentStorage.bucket
            this.key = key.toString()
        }
        client.deleteObject(request)
    }

    suspend fun presignedGetUrl(key: ObjectKey, duration: Duration): String = perform("presignedGetUrl", key) {
        presign(key.toString(), duration)
    }

    suspend fun presignedGetUrl(key: ExportKey, duration: Duration, attachment: Boolean = false): String =
        perform({ S3ExportStorageException("presignedGetUrl", key, it) }) {
            presign(key.toString(), duration, attachment)
        }

    private suspend fun presign(key: String, duration: Duration, attachment: Boolean = false): String {
        require(duration >= Duration.ofSeconds(1) && duration <= Duration.ofDays(7)) {
            "Presigned GET duration must be between 1 second and 7 days"
        }
        val request = getRequest(key, attachment)
        return client.presignGetObject(request, duration.toKotlinDuration()).url.toString()
    }

    override fun close() = client.close()

    private suspend fun uploadIfAbsent(key: String, bytes: ByteArray, contentType: String): Boolean =
        try {
            upload(key, bytes, contentType, ifNoneMatch = "*")
            true
        } catch (failure: S3Exception) {
            if (failure.status != HttpStatusCode.PreconditionFailed) throw failure
            false
        }

    private suspend fun upload(key: String, bytes: ByteArray, contentType: String, ifNoneMatch: String?) {
        val request = PutObjectRequest {
            bucket = this@S3SegmentStorage.bucket
            this.key = key
            this.contentType = contentType
            body = ByteStream.fromBytes(bytes)
            this.ifNoneMatch = ifNoneMatch
        }
        client.putObject(request)
    }

    private suspend fun download(key: String): ByteArray = client.getObject(getRequest(key)) { response ->
        checkNotNull(response.body) { "Missing S3 response body" }.toByteArray()
    }

    private fun getRequest(key: String, attachment: Boolean = false) = GetObjectRequest {
        bucket = this@S3SegmentStorage.bucket
        this.key = key
        if (attachment) responseContentDisposition = "attachment"
    }

    private inline fun <T> perform(operation: String, key: ObjectKey, action: () -> T): T =
        perform({ S3StorageException(operation, key, it) }, action)

    private inline fun <T> perform(wrap: (Exception) -> IOException, action: () -> T): T =
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            throw wrap(failure)
        }

    private val S3Exception.status: HttpStatusCode?
        get() = (sdkErrorMetadata.protocolResponse as? HttpResponse)?.status

    companion object {
        private const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

        fun open(
            config: S3StorageConfig = S3StorageConfig.fromEnvironment(),
            credentials: CredentialsProvider? = null,
        ): S3SegmentStorage {
            val client = S3Client {
                region = config.region
                endpointUrl = config.endpoint?.let(Url::parse)
                forcePathStyle = config.forcePathStyle
                credentialsProvider = credentials
            }
            return S3SegmentStorage(client, config.bucket)
        }
    }
}
