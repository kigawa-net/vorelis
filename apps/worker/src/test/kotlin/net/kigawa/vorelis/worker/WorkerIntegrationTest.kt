package net.kigawa.vorelis.worker

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.DockerClientFactory
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.mariadb.MariaDBContainer
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkerIntegrationTest {
    private val mariaDb = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private val localStack = LocalStackContainer("localstack/localstack:4.9.2").withServices("s3")
    private val credentials = StaticCredentialsProvider {
        accessKeyId = "test"
        secretAccessKey = "test"
    }
    private lateinit var persistence: MariaDbPersistence
    private lateinit var s3Config: S3StorageConfig

    @BeforeAll
    fun startContainers() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        mariaDb.start()
        localStack.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password),
        )
        s3Config = S3StorageConfig("vorelis-worker-segments", "us-east-1", localStack.endpoint.toString())
        S3Client {
            endpointUrl = Url.parse(checkNotNull(s3Config.endpoint))
            region = s3Config.region
            forcePathStyle = s3Config.forcePathStyle
            credentialsProvider = credentials
        }.use { client ->
            runBlocking { client.createBucket(CreateBucketRequest { bucket = s3Config.bucket }) }
        }
    }

    @AfterAll
    fun stopContainers() {
        try {
            if (::persistence.isInitialized) persistence.close()
        } finally {
            try {
                localStack.stop()
            } finally {
                mariaDb.stop()
            }
        }
    }

    @BeforeEach
    fun clearJobs() {
        execute("DELETE FROM processing_jobs")
    }

    @Test
    fun `one iteration uploads two segments and completes both jobs`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val first = newKey()
        val contents = mapOf(first to byteArrayOf(1, 2), first.copy(segment = 2) to byteArrayOf(3, 4))
        contents.forEach(spool::write)
        val jobs = contents.keys.map(::enqueue)

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            runOneClaim(UploadSegmentHandler(spool, storage))
            for ((key, bytes) in contents) assertArrayEquals(bytes, storage.get(key))
        }
        assertTrue(spool.list().isEmpty())
        for (job in jobs) assertEquals(JobStatus.COMPLETED, persistence.jobs.find(job.id)?.status)
    }

    @Test
    fun `reclaimed upload keeps the original S3 bytes and handles an absent spool segment`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val key = newKey()
        val original = byteArrayOf(1, 2)
        spool.write(key, original)
        val job = enqueue(key)

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val handler = UploadSegmentHandler(spool, storage)
            val firstDelivery = persistence.jobs.claim("interrupted-worker", Duration.ofMinutes(1)).single()
            handler.handle(firstDelivery)
            assertTrue(spool.list().isEmpty())
            assertArrayEquals(original, storage.get(key))

            // Replay after the first worker wrote to S3 and exited before completing the job.
            execute("UPDATE processing_jobs SET lease_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND")
            spool.write(key, byteArrayOf(9))
            runOneClaim(handler)
            val completed = checkNotNull(persistence.jobs.find(job.id))
            assertEquals(JobStatus.COMPLETED, completed.status)
            assertEquals(2, completed.attempts)
            assertTrue(spool.list().isEmpty())

            handler.handle(completed)
            assertArrayEquals(original, storage.get(key))
        }
    }

    @Test
    fun `missing S3 bucket leaves the segment and a retryable pending job`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val key = newKey()
        val bytes = byteArrayOf(7)
        spool.write(key, bytes)
        val job = enqueue(key)

        S3SegmentStorage.open(s3Config.copy(bucket = "vorelis-missing-bucket"), credentials).use { storage ->
            runOneClaim(UploadSegmentHandler(spool, storage))
        }

        val pending = checkNotNull(persistence.jobs.find(job.id))
        assertEquals(JobStatus.PENDING, pending.status)
        assertEquals(1, pending.attempts)
        assertEquals("Job handler failed (S3StorageException)", pending.lastError)
        assertTrue(pending.runAt > job.runAt)
        assertNull(pending.owner)
        assertNull(pending.leaseUntil)
        assertArrayEquals(bytes, spool.read(key))
    }

    private suspend fun runOneClaim(handler: JobHandler) {
        lateinit var loop: WorkerLoop
        val queue = object : JobLeaseQueue by persistence.jobs {
            override fun claim(owner: String, leaseDuration: Duration, limit: Int) =
                persistence.jobs.claim(owner, leaseDuration, limit).also { loop.requestShutdown() }
        }
        loop = WorkerLoop(queue, listOf(handler), WorkerLoopConfig(owner = "integration-worker"))
        withTimeout(30_000) { loop.run() }
    }

    private fun enqueue(key: ObjectKey) = persistence.jobs.enqueue(
        JobTypes.UPLOAD_SEGMENT, buildJsonObject { put("objectKey", JsonPrimitive(key.toString())) },
        key.toString(), runAt = Instant.EPOCH,
    )

    private fun execute(sql: String) {
        DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password).use { connection ->
            connection.createStatement().use { it.executeUpdate(sql) }
        }
    }

    private fun newKey() = ObjectKey(1u, 2u, UUID.randomUUID(), 3u, 1)
}
