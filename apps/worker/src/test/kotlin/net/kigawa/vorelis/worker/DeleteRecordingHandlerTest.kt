package net.kigawa.vorelis.worker

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Request
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.SegmentMetadata
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import net.kigawa.vorelis.webhook.WebhookConfig
import net.kigawa.vorelis.webhook.WebhookEvents
import net.kigawa.vorelis.webhook.WebhookSender
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.DockerClientFactory
import org.testcontainers.localstack.LocalStackContainer
import org.testcontainers.mariadb.MariaDBContainer
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DeleteRecordingHandlerTest {
    private val mariaDb = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private val localStack = LocalStackContainer("localstack/localstack:4.9.2").withServices("s3")
    private val credentials = StaticCredentialsProvider {
        accessKeyId = "test"
        secretAccessKey = "test"
    }
    private lateinit var persistence: MariaDbPersistence
    private lateinit var s3Config: S3StorageConfig
    private val start = Instant.parse("2026-01-02T03:04:05.000Z")

    @BeforeAll
    fun startContainers() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        mariaDb.start()
        localStack.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password),
        )
        s3Config = S3StorageConfig("vorelis-delete-segments", "us-east-1", localStack.endpoint.toString())
        s3Client().use { client ->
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

    @Test
    fun `deletes S3 objects spool files and rows then records an audit entry`(@TempDir root: Path) = runBlocking {
        val fixture = recording(601u, root)
        val job = enqueueDelete(fixture.session, "api")

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            assertTrue(s3Keys(fixture.prefix).isNotEmpty())
            DeleteRecordingHandler(fixture.spool, storage, persistence).handle(job)
            assertEquals(emptyList<String>(), s3Keys(fixture.prefix))
        }
        assertTrue(fixture.spool.list().none { it.key.sessionId == fixture.session })
        assertNull(persistence.sessions.find(fixture.session))
        assertTrue(persistence.segments.listBySession(fixture.session).isEmpty())
        assertNull(persistence.transcripts.findBySession(fixture.session))

        val audit = auditFor(fixture.session).single()
        assertEquals(fixture.guildId, audit.first)
        assertEquals(
            """{"sessionId":"${fixture.session}","segments":1,"exports":1,"source":"api"}""",
            audit.second,
        )
    }

    @Test
    fun `S3 failure keeps the rows so the job can be retried, and the retry succeeds`(@TempDir root: Path) = runBlocking {
        val fixture = recording(602u, root)
        val job = enqueueDelete(fixture.session, "retention")

        // A bucket that does not exist makes every S3 delete fail.
        val missing = S3StorageConfig("vorelis-missing-bucket", "us-east-1", localStack.endpoint.toString())
        S3SegmentStorage.open(missing, credentials).use { storage ->
            assertThrows(Exception::class.java) { runBlocking { DeleteRecordingHandler(fixture.spool, storage, persistence).handle(job) } }
        }
        assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(fixture.session)?.status)
        assertEquals(1, persistence.segments.listBySession(fixture.session).size)
        assertTrue(auditFor(fixture.session).isEmpty())

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            DeleteRecordingHandler(fixture.spool, storage, persistence).handle(job)
            assertEquals(emptyList<String>(), s3Keys(fixture.prefix))
        }
        assertNull(persistence.sessions.find(fixture.session))
        assertEquals(1, auditFor(fixture.session).size)
    }

    @Test
    fun `repeating a completed delete is a successful no-op and writes no second audit entry`(@TempDir root: Path) = runBlocking {
        // The export is never uploaded, so its delete must succeed as an absent object.
        val fixture = recording(603u, root, uploadExport = false)
        val job = enqueueDelete(fixture.session, "api")

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val handler = DeleteRecordingHandler(fixture.spool, storage, persistence)
            handler.handle(job)
            handler.handle(job)
        }
        assertNull(persistence.sessions.find(fixture.session))
        assertEquals(1, auditFor(fixture.session).size)
    }

    @Test
    fun `enqueues the deleted webhook before deleting so it can still be sent afterwards`(@TempDir root: Path) = runBlocking {
        val fixture = recording(605u, root)
        val job = enqueueDelete(fixture.session, "api")
        val secret = "delete-secret-0123456789abcdefghij"

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val handler = DeleteRecordingHandler(fixture.spool, storage, persistence, webhookEnabled = true)
            handler.handle(job)
            handler.handle(job) // already deleted: no second webhook
        }
        assertNull(persistence.sessions.find(fixture.session))

        val key = SendWebhookHandler.idempotencyKey(WebhookEvents.RECORDING_DELETED, fixture.session)
        val webhookJob = persistence.jobs.enqueue(JobTypes.SEND_WEBHOOK, buildJsonObject { }, key)
        assertEquals(JobTypes.SEND_WEBHOOK, webhookJob.type)
        assertEquals(fixture.session.toString(), webhookJob.payload.jsonObject.getValue("sessionId").jsonPrimitive.content)

        TestWebhookReceiver().use { receiver ->
            WebhookSender(WebhookConfig(receiver.url, secret)).use { sender ->
                SendWebhookHandler(persistence, sender).handle(webhookJob)
            }
            val request = receiver.requests.single()
            assertEquals(
                "sha256=${WebhookSender.sign(secret, request.headers.getValue("x-vorelis-timestamp"), request.body)}",
                request.headers["x-vorelis-signature"],
            )
            assertEquals("recording.deleted", request.headers["x-vorelis-event"])
            val recording = Json.parseToJsonElement(request.body).jsonObject.getValue("recording").jsonObject
            assertEquals(fixture.session.toString(), recording.getValue("id").jsonPrimitive.content)
            assertEquals("605", recording.getValue("guildId").jsonPrimitive.content)
            assertEquals("1605", recording.getValue("channelId").jsonPrimitive.content)
            assertEquals("DELETED", recording.getValue("status").jsonPrimitive.content)
            assertEquals(start.plusSeconds(60).toString(), recording.getValue("endedAt").jsonPrimitive.content)
        }
    }

    @Test
    fun `no webhook job is enqueued when webhooks are disabled`(@TempDir root: Path) = runBlocking {
        val fixture = recording(606u, root)
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            DeleteRecordingHandler(fixture.spool, storage, persistence).handle(enqueueDelete(fixture.session, "api"))
        }
        val key = SendWebhookHandler.idempotencyKey(WebhookEvents.RECORDING_DELETED, fixture.session)
        val probe = persistence.jobs.enqueue(JobTypes.SEND_WEBHOOK, buildJsonObject { put("probe", true) }, key)
        assertEquals(true, probe.payload.jsonObject.containsKey("probe"))
    }

    @Test
    fun `payload source must be api or retention`(@TempDir root: Path) = runBlocking {
        val fixture = recording(604u, root)
        val job = persistence.jobs.enqueue(
            JobTypes.DELETE_RECORDING,
            buildJsonObject {
                put("sessionId", fixture.session.toString())
                put("source", "elsewhere")
            },
            "${JobTypes.DELETE_RECORDING}:${fixture.session}:bad",
            sessionId = fixture.session,
        )
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val error = assertThrows(InvalidJobPayloadException::class.java) {
                runBlocking { DeleteRecordingHandler(fixture.spool, storage, persistence).handle(job) }
            }
            assertEquals("Invalid job payload", error.message)
        }
        assertNotNull(persistence.sessions.find(fixture.session))
    }

    private class Fixture(val session: UUID, val guildId: UUID, val prefix: String, val spool: LocalSpool)

    private fun recording(discordGuild: ULong, root: Path, uploadExport: Boolean = true): Fixture {
        val guild = persistence.guilds.upsert(discordGuild, "Guild $discordGuild")
        val channel = persistence.channels.upsert(guild.id, discordGuild + 1000u, "Channel")
        val session = persistence.sessions.create(guild.id, channel.id).id
        persistence.sessions.setStartedAt(session, start)
        persistence.sessions.setEndedAt(session, start.plusSeconds(60))
        persistence.sessions.transition(session, RecordingStatus.IDLE, RecordingStatus.COMPLETED)

        val segmentKey = ObjectKey(discordGuild, discordGuild + 1000u, session, discordGuild, 1)
        val exportKey = ExportKey(discordGuild, discordGuild + 1000u, session, "mix.ogg")
        val spool = LocalSpool(root)
        val spooledKey = ObjectKey(discordGuild, discordGuild + 1000u, session, discordGuild, 2)
        spool.write(spooledKey, byteArrayOf(9))

        val track = persistence.tracks.upsert(session, discordGuild, 1u)
        persistence.segments.register(
            SegmentMetadata(session, track.id, 1, segmentKey.toString(), 1, 2, 0, 20),
        )
        persistence.exports.register(session, "ogg", exportKey.toString(), 2)
        persistence.transcripts.save(session, "ja", "model", "text", 1.0, emptyList())

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            runBlocking {
                storage.put(segmentKey, byteArrayOf(1, 2))
                if (uploadExport) storage.put(exportKey, byteArrayOf(3, 4))
            }
        }
        // Object keys start with "<guild>/<channel>/<session>/" using the Discord IDs.
        return Fixture(session, guild.id, "$discordGuild/${discordGuild + 1000u}/$session/", spool)
    }

    private fun enqueueDelete(session: UUID, source: String): Job = persistence.jobs.enqueue(
        JobTypes.DELETE_RECORDING,
        buildJsonObject {
            put("sessionId", JsonPrimitive(session.toString()))
            put("source", source)
        },
        JobTypes.deleteRecordingKey(session),
        runAt = Instant.EPOCH,
        sessionId = session,
    )

    private fun s3Keys(prefix: String): List<String> = runBlocking {
        s3Client().use { client ->
            client.listObjectsV2(ListObjectsV2Request {
                bucket = s3Config.bucket
                this.prefix = prefix
            }).contents.orEmpty().mapNotNull { it.key }
        }
    }

    /** Audit rows for the session as (guildId, details JSON). */
    private fun auditFor(session: UUID): List<Pair<UUID?, String>> =
        java.sql.DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT guild_id, details FROM audit_logs WHERE action = 'recording.delete'").use { rs ->
                    buildList {
                        while (rs.next()) {
                            val details = rs.getString(2)
                            if (details.contains(session.toString())) {
                                val guild = rs.getBytes(1)?.let { bytes ->
                                    java.nio.ByteBuffer.wrap(bytes).let { UUID(it.long, it.long) }
                                }
                                add(guild to details)
                            }
                        }
                    }
                }
            }
        }

    private fun s3Client() = S3Client {
        endpointUrl = Url.parse(checkNotNull(s3Config.endpoint))
        region = s3Config.region
        forcePathStyle = s3Config.forcePathStyle
        credentialsProvider = credentials
    }
}
