package net.kigawa.vorelis.storage.s3

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.sdk.kotlin.services.s3.model.PutObjectRequest
import aws.sdk.kotlin.services.s3.model.PutObjectResponse
import aws.sdk.kotlin.services.s3.model.S3Exception
import aws.smithy.kotlin.runtime.content.ByteStream
import aws.smithy.kotlin.runtime.http.HttpStatusCode
import aws.smithy.kotlin.runtime.http.response.HttpResponse as SdkHttpResponse
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.DockerClientFactory
import org.testcontainers.localstack.LocalStackContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3SegmentStorageTest {
    private val bucket = "vorelis-test-segments"
    private lateinit var container: LocalStackContainer
    private lateinit var config: S3StorageConfig
    private lateinit var credentials: StaticCredentialsProvider
    private lateinit var client: S3Client

    @BeforeAll
    fun startLocalStack() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container = LocalStackContainer("localstack/localstack:4.9.2")
            .withServices("s3")
            .withEnv("S3_VALIDATE_SIGNATURES", "1")
        container.start()
        val endpoint = container.endpoint.toString()
        config = S3StorageConfig.fromEnvironment(
            mapOf(
                "VORELIS_S3_BUCKET" to bucket,
                "VORELIS_S3_REGION" to "us-east-1",
                "VORELIS_S3_ENDPOINT" to endpoint,
            ),
        )
        credentials = StaticCredentialsProvider {
            accessKeyId = "test"
            secretAccessKey = "test"
        }
        client = S3Client {
            region = config.region
            endpointUrl = Url.parse(endpoint)
            forcePathStyle = config.forcePathStyle
            credentialsProvider = credentials
        }
        val bucketRequest = CreateBucketRequest { bucket = this@S3SegmentStorageTest.bucket }
        runBlocking { client.createBucket(bucketRequest) }
    }

    @AfterAll
    fun stopLocalStack() {
        try {
            if (::client.isInitialized) client.close()
        } finally {
            if (::container.isInitialized) container.stop()
        }
    }

    @Test
    fun `put get exists presigned HTTP GET and delete against LocalStack`() = runBlocking {
        val key = newKey()
        val content = byteArrayOf(1, 2, 3)
        S3SegmentStorage.open(config, credentials).use { storage ->
            storage.put(key, byteArrayOf(0))
            storage.put(key, content)
            assertArrayEquals(content, storage.get(key))
            assertTrue(storage.exists(key))

            val url = storage.presignedGetUrl(key, Duration.ofMinutes(5))
            val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build()
            val response = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofByteArray()) }
            assertEquals(200, response.statusCode())
            assertArrayEquals(content, response.body())
            assertEquals("application/octet-stream", response.headers().firstValue("Content-Type").orElseThrow())

            storage.delete(key)
            assertFalse(storage.exists(key))
        }
    }

    @Test
    fun `conditional put creates a segment and leaves existing bytes intact`() = runBlocking {
        val key = newKey()
        val content = byteArrayOf(1)
        val replacement = byteArrayOf(2)
        S3SegmentStorage.open(config, credentials).use { storage ->
            storage.putIfAbsent(key, content)
            val request = PutObjectRequest {
                bucket = config.bucket
                this.key = key.toString()
                body = ByteStream.fromBytes(replacement)
                ifNoneMatch = "*"
            }
            val failure = assertInstanceOf(
                S3Exception::class.java,
                runCatching { client.putObject(request) }.exceptionOrNull(),
            )
            val response = assertInstanceOf(SdkHttpResponse::class.java, failure.sdkErrorMetadata.protocolResponse)
            assertEquals(HttpStatusCode.PreconditionFailed, response.status)

            storage.putIfAbsent(key, replacement)
            assertArrayEquals(content, storage.get(key))
        }
    }

    @Test
    fun `uploader keeps the failed segment and retries it on the next pass`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val first = newKey()
        val failed = first.copy(segment = 2)
        val last = first.copy(segment = 3)
        val contents = mapOf(first to byteArrayOf(1), failed to byteArrayOf(2), last to byteArrayOf(3))
        contents.forEach(spool::write)

        val partialClient = object : S3Client by client {
            override suspend fun putObject(input: PutObjectRequest): PutObjectResponse {
                val request = if (input.key == failed.toString()) {
                    input.copy { bucket = "vorelis-missing-bucket" }
                } else {
                    input
                }
                return client.putObject(request)
            }
        }
        val partial = SpoolUploader(spool, S3SegmentStorage(partialClient, bucket)).uploadPending()
        assertEquals(2, partial.uploaded)
        assertEquals(setOf(failed), partial.failures.keys)
        val failure = assertInstanceOf(S3StorageException::class.java, partial.failures.getValue(failed))
        assertEquals("putIfAbsent", failure.operation)
        assertEquals(failed, failure.key)
        val serviceFailure = assertInstanceOf(S3Exception::class.java, failure.cause)
        assertEquals("NoSuchBucket", serviceFailure.sdkErrorMetadata.errorCode)
        val serviceResponse = assertInstanceOf(SdkHttpResponse::class.java, serviceFailure.sdkErrorMetadata.protocolResponse)
        assertEquals(HttpStatusCode.NotFound, serviceResponse.status)
        assertEquals(listOf(failed), spool.list().map { it.key })

        S3SegmentStorage.open(config, credentials).use { storage ->
            assertArrayEquals(contents.getValue(first), storage.get(first))
            assertArrayEquals(contents.getValue(last), storage.get(last))
            assertFalse(storage.exists(failed))
            assertArrayEquals(contents.getValue(failed), spool.read(failed))

            val retry = SpoolUploader(LocalSpool(root), storage).uploadPending()
            assertEquals(1, retry.uploaded)
            assertTrue(retry.failures.isEmpty())
            assertTrue(spool.list().isEmpty())
            assertArrayEquals(contents.getValue(failed), storage.get(failed))
        }
    }

    @Test
    fun `checkBucket succeeds for an existing bucket and fails for a missing one`() = runBlocking {
        S3SegmentStorage.open(config, credentials).use { it.checkBucket() }
        val missing = S3StorageConfig(bucket = "vorelis-missing-bucket", region = config.region, endpoint = config.endpoint)
        S3SegmentStorage.open(missing, credentials).use { storage ->
            assertThrows(S3Exception::class.java) { runBlocking { storage.checkBucket() } }
        }
    }

    private fun newKey() = ObjectKey(1u, 2u, UUID.randomUUID(), 3u, 1)
}
