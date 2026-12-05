package net.kigawa.vorelis.worker

import aws.sdk.kotlin.runtime.auth.credentials.StaticCredentialsProvider
import aws.sdk.kotlin.services.s3.S3Client
import aws.sdk.kotlin.services.s3.model.CreateBucketRequest
import aws.sdk.kotlin.services.s3.model.ListObjectsV2Request
import aws.smithy.kotlin.runtime.net.url.Url
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import net.kigawa.vorelis.audio.OpusPackWriter
import net.kigawa.vorelis.audio.RecordedPacket
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.Job
import net.kigawa.vorelis.persistence.JobLeaseQueue
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.storage.api.ExportKey
import net.kigawa.vorelis.storage.api.ObjectKey
import net.kigawa.vorelis.storage.local.LocalSpool
import net.kigawa.vorelis.storage.s3.S3SegmentStorage
import net.kigawa.vorelis.storage.s3.S3StorageConfig
import net.kigawa.vorelis.summarization.ChatClient
import net.kigawa.vorelis.summarization.ChatException
import net.kigawa.vorelis.summarization.SummaryGenerator
import net.kigawa.vorelis.summarization.SummaryResult
import net.kigawa.vorelis.transcription.Transcriber
import net.kigawa.vorelis.transcription.TranscriptionResult
import net.kigawa.vorelis.transcription.TranscriptionSegment
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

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
            // Recover an attempt that already performed the conditional PUT.
            storage.putIfAbsent(first, contents.getValue(first))
            runOneClaim(UploadSegmentHandler(spool, storage, persistence))
            for ((key, bytes) in contents) assertArrayEquals(bytes, storage.get(key))
        }
        assertTrue(spool.list().isEmpty())
        val segments = persistence.segments.listBySession(first.sessionId)
        assertEquals(contents.keys.map(ObjectKey::toString), segments.map { it.objectKey })
        assertEquals(listOf(2L, 2L), segments.map { it.bytes })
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
            val handler = UploadSegmentHandler(spool, storage, persistence)
            val firstDelivery = persistence.jobs.claim("interrupted-worker", Duration.ofMinutes(1)).single()
            handler.handle(firstDelivery)
            assertTrue(spool.list().isEmpty())
            assertArrayEquals(original, storage.get(key))
            val registered = persistence.segments.listBySession(key.sessionId)
            assertEquals(original.size.toLong(), registered.single().bytes)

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
            assertEquals(registered, persistence.segments.listBySession(key.sessionId))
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
            runOneClaim(UploadSegmentHandler(spool, storage, persistence))
        }

        val pending = checkNotNull(persistence.jobs.find(job.id))
        assertEquals(JobStatus.PENDING, pending.status)
        assertEquals(1, pending.attempts)
        assertEquals("Job handler failed (S3StorageException)", pending.lastError)
        assertTrue(pending.runAt > job.runAt)
        assertNull(pending.owner)
        assertNull(pending.leaseUntil)
        assertArrayEquals(bytes, spool.read(key))
        assertTrue(persistence.segments.listBySession(key.sessionId).isEmpty())
    }

    @Test
    fun `invalid upload metadata and mismatched or missing tracks fail permanently`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val key = newKey()
        spool.write(key, byteArrayOf(1))
        val track = persistence.tracks.upsert(key.sessionId, key.userId, 1u)
        val wrongUser = persistence.tracks.upsert(key.sessionId, key.userId + 1u, 1u)
        val wrongSession = persistence.tracks.upsert(recordingKey().sessionId, key.userId, 1u)
        val valid = uploadPayload(key, track.id, 0, 20, 1)
        val malformed = listOf("null", "[]", "{}", """{"objectKey":42}""", """{"objectKey":"invalid"}""")
        val invalid = malformed.map(Json::parseToJsonElement) + valid.keys.map { JsonObject(valid - it) } + listOf(
            JsonObject(valid + ("objectKey" to JsonPrimitive("invalid"))),
            JsonObject(valid + ("trackId" to JsonPrimitive("1-1-1-1-1"))),
            JsonObject(valid + ("startMillis" to JsonPrimitive(-1))),
            JsonObject(valid + ("endMillis" to JsonPrimitive(-1))),
            JsonObject(valid + ("packetCount" to JsonPrimitive(-1))),
            uploadPayload(key, UUID.randomUUID(), 0, 20, 1),
            uploadPayload(key, wrongUser.id, 0, 20, 1),
            uploadPayload(key, wrongSession.id, 0, 20, 1),
        )
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val handler = UploadSegmentHandler(spool, storage, persistence)
            for ((index, payload) in invalid.withIndex()) {
                val job = persistence.jobs.enqueue(JobTypes.UPLOAD_SEGMENT, payload, "invalid-$index")
                runOneClaim(handler)
                assertPermanentFailure(job, "Invalid job payload")
            }
            assertTrue(!storage.exists(key))
        }
        assertEquals(key, spool.list().single().key)
        assertTrue(persistence.segments.listBySession(key.sessionId).isEmpty())
    }

    @Test
    fun `missing unregistered spool segment fails even when S3 already has the object`(@TempDir root: Path) = runBlocking {
        val spool = LocalSpool(root)
        val key = newKey()
        val job = enqueue(key)
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            storage.putIfAbsent(key, byteArrayOf(1))
            runOneClaim(UploadSegmentHandler(spool, storage, persistence))
        }
        assertPermanentFailure(job, "Segment is missing from the spool and has no matching registration")
        assertTrue(persistence.segments.listBySession(key.sessionId).isEmpty())
    }

    @Test
    fun `mix includes both speakers after upload deletes all spool files and replay preserves export`(@TempDir root: Path) = runBlocking {
        assumeTrue(commandAvailable("ffmpeg") && commandAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val spool = LocalSpool(root.resolve("spool"))
        val key = recordingKey()
        assertTrue(persistence.sessions.transition(key.sessionId, RecordingStatus.IDLE, RecordingStatus.RECORDING))
        val uploads = writeTone(spool, key, root, user = 3u, frequency = 440, delayMillis = 0) +
            writeTone(spool, key, root, user = 4u, frequency = 880, delayMillis = 500)
        assertEquals(4, spool.list().size)

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            assertEquals(uploads.map { it.id }.toSet(),
                runOneClaim(UploadSegmentHandler(spool, storage, persistence)).map { it.id }.toSet())
            for (upload in uploads) assertEquals(JobStatus.COMPLETED, persistence.jobs.find(upload.id)?.status)
            assertTrue(spool.list().isEmpty())
            val segments = persistence.segments.listBySession(key.sessionId)
            assertEquals(setOf(3uL, 4uL), segments.map { it.userId }.toSet())
            assertEquals(listOf(2L, 2L, 1_000_000L, 1_000_000L), segments.map { it.seqNo })
            assertEquals(100L, segments.sumOf { it.packetCount })
            for (segment in segments) {
                assertEquals(segment.bytes, storage.get(ObjectKey.parse(segment.objectKey)).size.toLong())
            }

            assertTrue(persistence.sessions.transition(key.sessionId, RecordingStatus.RECORDING, RecordingStatus.FINALIZING))
            val finalize = enqueueFinalize(key)
            val handlers = recordingHandlers(storage)
            assertEquals(finalize.id, runOneClaim(*handlers).single().id)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(finalize.id)?.status)
            assertEquals(RecordingStatus.PROCESSING, persistence.sessions.find(key.sessionId)?.status)
            val mix = runOneClaim(*handlers).single()
            assertEquals(JobTypes.MIX_AUDIO, mix.type)
            assertEquals("MIX_AUDIO:${key.sessionId}", mix.idempotencyKey)
            assertEquals(finalize.payload, mix.payload)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(mix.id)?.status)

            val original = storage.get(key)
            val output = Files.write(root.resolve("downloaded.ogg"), original)
            val metadata = probe(root, output)
            assertEquals("opus", metadata["codec_name"])
            assertEquals(1.5, metadata.getValue("duration").toDouble(), 0.025)
            assertMixedTones(root, output)
            val rows = persistence.exports.listBySession(key.sessionId)
            val export = rows.single()
            assertEquals(key.toString(), export.objectKey)
            assertEquals("ogg", export.format)
            assertNull(export.trackId)
            assertEquals(original.size.toLong(), export.bytes)
            assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(key.sessionId)?.status)

            // Redeliver both jobs through the real queue as expired claims.
            execute("""
                UPDATE processing_jobs
                SET status = 'RUNNING', owner = 'interrupted-worker',
                    lease_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE type IN ('FINALIZE_RECORDING', 'MIX_AUDIO')
            """.trimIndent())
            assertEquals(setOf(finalize.id, mix.id), runOneClaim(*handlers).map { it.id }.toSet())
            for (id in listOf(finalize.id, mix.id)) {
                val replayed = checkNotNull(persistence.jobs.find(id))
                assertEquals(JobStatus.COMPLETED, replayed.status)
                assertEquals(2, replayed.attempts)
            }
            // Reprocess with the session still in PROCESSING, as after a failure before the final state update.
            assertTrue(persistence.sessions.transition(key.sessionId, RecordingStatus.COMPLETED, RecordingStatus.PROCESSING))
            handlers.single { it.type == JobTypes.MIX_AUDIO }.handle(mix)
            assertArrayEquals(original, storage.get(key))
            assertEquals(rows, persistence.exports.listBySession(key.sessionId))
            assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(key.sessionId)?.status)
            s3Client().use { client ->
                val objects = client.listObjectsV2(ListObjectsV2Request {
                    bucket = s3Config.bucket
                    prefix = key.toString().substringBeforeLast('/') + "/"
                })
                assertEquals(listOf(key.toString()), objects.contents.orEmpty().map { it.key })
                println("ffprobe $metadata, recording_exports=${rows.size}, s3_objects=${objects.keyCount}")
            }
        }
    }

    @Test
    fun `mix upload failure retries and a session without registered segments exports silence`(@TempDir root: Path) = runBlocking {
        assumeTrue(commandAvailable("ffmpeg") && commandAvailable("ffprobe"), "ffmpeg and ffprobe are required")
        val key = recordingKey()
        assertTrue(persistence.sessions.transition(key.sessionId, RecordingStatus.IDLE, RecordingStatus.FINALIZING))
        enqueueFinalize(key)
        val mix = S3SegmentStorage.open(s3Config.copy(bucket = "vorelis-missing-bucket"), credentials).use { storage ->
            val handlers = recordingHandlers(storage)
            runOneClaim(*handlers)
            runOneClaim(*handlers).single()
        }
        val pending = checkNotNull(persistence.jobs.find(mix.id))
        assertEquals(JobStatus.PENDING, pending.status)
        assertEquals("Job handler failed (S3ExportStorageException)", pending.lastError)
        assertEquals(RecordingStatus.PROCESSING, persistence.sessions.find(key.sessionId)?.status)
        assertTrue(persistence.exports.listBySession(key.sessionId).isEmpty())

        execute("UPDATE processing_jobs SET run_at = UTC_TIMESTAMP(3) WHERE type = 'MIX_AUDIO'")
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            assertEquals(mix.id, runOneClaim(*recordingHandlers(storage)).single().id)
            val output = Files.write(root.resolve("silent.ogg"), storage.get(key))
            val metadata = probe(root, output)
            assertEquals("opus", metadata["codec_name"])
            // Ogg duration includes the Opus encoder pre-skip in addition to the 20 ms of PCM.
            assertEquals(0.02, metadata.getValue("duration").toDouble(), 0.008)
            println("ffprobe empty mix $metadata")
        }
        assertEquals(JobStatus.COMPLETED, persistence.jobs.find(mix.id)?.status)
        assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(key.sessionId)?.status)
        assertEquals(1, persistence.exports.listBySession(key.sessionId).size)
        assertEquals(0L, count("SELECT COUNT(*) FROM processing_jobs WHERE type = 'TRANSCRIBE_AUDIO'"))
    }

    @Test
    fun `enabled STT transcribes the S3 mix and replaces its transcript when redelivered`(@TempDir root: Path) = runBlocking {
        assumeTrue(commandAvailable("ffmpeg"), "ffmpeg is required")
        val spool = LocalSpool(root.resolve("spool"))
        val key = recordingKey()
        val sessionId = key.sessionId
        assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.RECORDING))
        // 無音のミックスには文字起こしを投入しない仕様（382afd5）なので、実音声を用意する。
        val uploads = writeTone(spool, key, root, user = 3u, frequency = 440, delayMillis = 0)

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            assertEquals(uploads.map { it.id }.toSet(),
                runOneClaim(UploadSegmentHandler(spool, storage, persistence)).map { it.id }.toSet())
            assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.RECORDING, RecordingStatus.FINALIZING))
            val finalize = enqueueFinalize(key)
            val mixer = MixAudioHandler(persistence, storage, sttEnabled = true)
            runOneClaim(FinalizeRecordingHandler(persistence.sessions, persistence.jobs))
            val mix = runOneClaim(mixer).single()
            assertEquals(JobTypes.MIX_AUDIO, mix.type)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(mix.id)?.status)
            assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(sessionId)?.status)
            mixer.handle(mix)
            assertEquals(1L, count("SELECT COUNT(*) FROM processing_jobs WHERE type = 'TRANSCRIBE_AUDIO'"))

            val expectedAudio = storage.get(key)
            assertEquals("OggS", expectedAudio.decodeToString(0, 4))
            var attempt = 0
            val fake = Transcriber { audio, filename, language ->
                assertArrayEquals(expectedAudio, audio)
                assertEquals("mixed.ogg", filename)
                assertEquals("ja", language)
                attempt++
                TranscriptionResult(
                    "text $attempt", "ja", 0.02,
                    listOf(TranscriptionSegment(10, 20, "second $attempt"), TranscriptionSegment(0, 10, "first $attempt")),
                )
            }
            val handler = TranscribeAudioHandler(persistence, storage, fake, "fake-model", "ja")
            val job = runOneClaim(handler).single()
            assertEquals(JobTypes.TRANSCRIBE_AUDIO, job.type)
            assertEquals("TRANSCRIBE_AUDIO:$sessionId", job.idempotencyKey)
            assertEquals(finalize.payload, job.payload)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(job.id)?.status)
            val first = checkNotNull(persistence.transcripts.findBySession(sessionId))
            assertEquals("fake-model", first.model)
            assertEquals("ja", first.language)
            assertEquals("text 1", first.text)
            assertEquals(listOf(0L, 10L), first.segments.map { it.startMillis })
            assertEquals(listOf("first 1", "second 1"), first.segments.map { it.text })

            execute("""
                UPDATE processing_jobs
                SET status = 'RUNNING', owner = 'interrupted-worker',
                    lease_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE type = 'TRANSCRIBE_AUDIO'
            """.trimIndent())
            assertEquals(job.id, runOneClaim(handler).single().id)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(job.id)?.status)
            assertEquals(2, persistence.jobs.find(job.id)?.attempts)
            val replayed = checkNotNull(persistence.transcripts.findBySession(sessionId))
            assertEquals(first.id, replayed.id)
            assertEquals("text 2", replayed.text)
            assertEquals(listOf("first 2", "second 2"), replayed.segments.map { it.text })
            val transcriptRow = "UNHEX(REPLACE('${first.id}', '-', ''))"
            assertEquals(1L, count("SELECT COUNT(*) FROM transcripts WHERE id = $transcriptRow"))
            assertEquals(2L, count("SELECT COUNT(*) FROM transcript_segments WHERE transcript_id = $transcriptRow"))
            assertEquals(2L, count("SELECT COUNT(*) FROM transcript_segments WHERE transcript_id = $transcriptRow AND user_id IS NULL"))
            assertEquals(0L, count("SELECT COUNT(*) FROM processing_jobs WHERE type = 'GENERATE_SUMMARY'"))
            assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(sessionId)?.status)
        }
    }

    @Test
    fun `per-track STT attributes speakers, offsets time, replaces only its own track and completes the transcript`(
        @TempDir root: Path,
    ) = runBlocking {
        assumeTrue(commandAvailable("ffmpeg"), "ffmpeg is required")
        val spool = LocalSpool(root.resolve("spool"))
        val key = recordingKey()
        val sessionId = key.sessionId
        assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.RECORDING))
        val uploads = writeTone(spool, key, root, user = 3u, frequency = 440, delayMillis = 0) +
            writeTone(spool, key, root, user = 4u, frequency = 880, delayMillis = 500)

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            runOneClaim(UploadSegmentHandler(spool, storage, persistence))
            assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.RECORDING, RecordingStatus.FINALIZING))
            enqueueFinalize(key)
            val handlers = arrayOf(
                FinalizeRecordingHandler(persistence.sessions, persistence.jobs),
                MixAudioHandler(persistence, storage, sttEnabled = true, sttPerTrack = true),
            )
            runOneClaim(*handlers)
            runOneClaim(*handlers)
            assertEquals(RecordingStatus.COMPLETED, persistence.sessions.find(sessionId)?.status)

            val jobs = persistence.jobs.claim("test-worker", Duration.ofMinutes(5), 10)
                .filter { it.type == JobTypes.TRANSCRIBE_AUDIO }
            assertEquals(2, jobs.size)
            assertEquals(
                persistence.tracks.listBySession(sessionId).map { "TRANSCRIBE_AUDIO:$sessionId:${it.id}" }.toSet(),
                jobs.map { it.idempotencyKey }.toSet(),
            )
            val byUser = persistence.tracks.listBySession(sessionId).associate { it.userId to it.id }
            val jobFor = { user: ULong -> jobs.single { (it.payload as JsonObject)["trackId"] == JsonPrimitive(byUser.getValue(user).toString()) } }

            var attempt = 0
            val fake = Transcriber { audio, _, _ ->
                assertEquals("OggS", audio.decodeToString(0, 4))
                attempt++
                TranscriptionResult(
                    "ignored", "ja", 0.8,
                    listOf(TranscriptionSegment(0, 100, "a$attempt"), TranscriptionSegment(200, 300, "b$attempt")),
                )
            }
            val handler = TranscribeAudioHandler(persistence, storage, fake, "fake-model", "ja")

            handler.handle(jobFor(3u))
            val partial = checkNotNull(persistence.transcripts.findBySession(sessionId))
            assertNull(partial.text)
            assertEquals(listOf(0L, 200L), partial.segments.map { it.startMillis })
            assertEquals(setOf<ULong?>(3uL), partial.segments.map { it.userId }.toSet())

            handler.handle(jobFor(4u))
            val full = checkNotNull(persistence.transcripts.findBySession(sessionId))
            // User 4 starts 500 ms into the session, so its segments are shifted by that offset.
            assertEquals(listOf(0L, 200L, 500L, 700L), full.segments.map { it.startMillis })
            assertEquals(listOf(3uL, 3uL, 4uL, 4uL), full.segments.map { it.userId })
            assertEquals("a1\nb1\na2\nb2", full.text)

            // Re-running one track replaces only its rows and does not duplicate them.
            handler.handle(jobFor(3u))
            val replayed = checkNotNull(persistence.transcripts.findBySession(sessionId))
            assertEquals(full.id, replayed.id)
            assertEquals(listOf("a3", "b3", "a2", "b2"), replayed.segments.map { it.text })
            assertEquals(listOf(3uL, 3uL, 4uL, 4uL), replayed.segments.map { it.userId })
            assertEquals("a3\nb3\na2\nb2", replayed.text)
            assertEquals(
                0L,
                count("SELECT COUNT(*) FROM transcript_segments WHERE user_id IS NULL AND transcript_id = UNHEX(REPLACE('${full.id}', '-', ''))"),
            )
        }
    }

    @Test
    fun `per-track STT skips a session whose track has no segments`() = runBlocking {
        val key = recordingKey()
        val sessionId = key.sessionId
        val track = persistence.tracks.upsert(sessionId, 9u, 1u)
        execute("UPDATE recording_sessions SET status = 'COMPLETED' WHERE id = UNHEX(REPLACE('$sessionId', '-', ''))")
        persistence.jobs.enqueue(
            JobTypes.TRANSCRIBE_AUDIO,
            buildJsonObject {
                put("sessionId", JsonPrimitive(sessionId.toString()))
                put("trackId", JsonPrimitive(track.id.toString()))
            },
            "TRANSCRIBE_AUDIO:$sessionId:${track.id}", sessionId = sessionId,
        )
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val fake = Transcriber { _, _, _ -> error("STT must not be called") }
            val job = runOneClaim(TranscribeAudioHandler(persistence, storage, fake, "fake-model")).single()
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(job.id)?.status)
        }
        assertNull(persistence.transcripts.findBySession(sessionId))
    }

    @Test
    fun `enabled summary follows mock transcription and replays update one MariaDB row`() = runBlocking {
        val key = recordingKey()
        val sessionId = key.sessionId
        val bytes = byteArrayOf(1, 2, 3)
        assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        persistence.exports.register(sessionId, "ogg", key.toString(), bytes.size.toLong())

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            storage.put(key, bytes)
            val transcriber = Transcriber { audio, _, _ ->
                assertArrayEquals(bytes, audio)
                TranscriptionResult("来週までに確認", "ja", 1.0, listOf(TranscriptionSegment(0, 1000, "来週までに確認")))
            }
            val handler = TranscribeAudioHandler(persistence, storage, transcriber, "mock-stt", summaryEnabled = true)
            val transcriptionJob = enqueueRecordingJob(JobTypes.TRANSCRIBE_AUDIO, sessionId)
            runOneClaim(handler)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(transcriptionJob.id)?.status)
            val transcript = checkNotNull(persistence.transcripts.findBySession(sessionId))
            assertTrue(persistence.jobs.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))

            handler.handle(transcriptionJob)
            assertEquals(1L, count("SELECT COUNT(*) FROM processing_jobs WHERE type = 'GENERATE_SUMMARY'"))
            var calls = 0
            val generator = SummaryGenerator(ChatClient { _, user ->
                assertTrue("来週までに確認" in user)
                assertTrue("[0–1000 ms] 来週までに確認" in user)
                SummaryResult("## 次アクション\n- 来週までに確認 ${++calls}", "mock-llm")
            })
            val summaryHandler = GenerateSummaryHandler(persistence, generator)
            val summaryJob = runOneClaim(summaryHandler).single()
            assertEquals("GENERATE_SUMMARY:$sessionId", summaryJob.idempotencyKey)
            assertEquals(sessionId, summaryJob.sessionId)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(summaryJob.id)?.status)
            val first = checkNotNull(persistence.summaries.findByTranscript(transcript.id))
            assertEquals("mock-llm", first.model)
            assertEquals("## 次アクション\n- 来週までに確認 1", first.markdown)

            summaryHandler.handle(summaryJob)
            val second = checkNotNull(persistence.summaries.findBySession(sessionId))
            assertEquals(first.id, second.id)
            assertEquals(first.createdAt, second.createdAt)
            assertEquals("## 次アクション\n- 来週までに確認 2", second.markdown)
        }
    }

    @Test
    fun `summary jobs retry missing transcripts and transient LLM errors but fail permanently for 4xx`() = runBlocking {
        val missing = recordingKey().sessionId
        val missingJob = enqueueRecordingJob(JobTypes.GENERATE_SUMMARY, missing)
        val scenarios = listOf(401 to JobStatus.FAILED, 429 to JobStatus.PENDING, 503 to JobStatus.PENDING, null to JobStatus.PENDING)
        val jobs = scenarios.map { (status, expected) ->
            val id = recordingKey().sessionId
            persistence.transcripts.save(id, null, "mock-stt", status.toString(), null, emptyList())
            enqueueRecordingJob(JobTypes.GENERATE_SUMMARY, id) to expected
        }
        val generator = SummaryGenerator(ChatClient { _, user ->
            throw ChatException(user.lineSequence().drop(1).first().toIntOrNull())
        })
        val handler = GenerateSummaryHandler(persistence, generator)
        runOneClaim(handler)
        runOneClaim(handler)

        for ((job, expected) in jobs + (missingJob to JobStatus.PENDING)) {
            val result = checkNotNull(persistence.jobs.find(job.id))
            assertEquals(expected, result.status, result.lastError)
            assertEquals(1, result.attempts)
            assertNull(persistence.summaries.findBySession(checkNotNull(job.sessionId)))
        }
    }

    private fun enqueueRecordingJob(type: String, sessionId: UUID) = persistence.jobs.enqueue(
        type,
        buildJsonObject { put("sessionId", JsonPrimitive(sessionId.toString())) },
        "$type:$sessionId",
        runAt = Instant.EPOCH,
        sessionId = sessionId,
    )

    @Test
    fun `transcription is retried if the mixed export has not been registered`() = runBlocking {
        val key = recordingKey()
        val sessionId = key.sessionId
        assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        val job = persistence.jobs.enqueue(
            JobTypes.TRANSCRIBE_AUDIO,
            buildJsonObject { put("sessionId", JsonPrimitive(sessionId.toString())) },
            "TRANSCRIBE_AUDIO:$sessionId",
            sessionId = sessionId,
        )
        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            val fake = Transcriber { _, _, _ -> error("Unexpected STT request") }
            runOneClaim(TranscribeAudioHandler(persistence, storage, fake, "fake-model"))
        }
        val pending = checkNotNull(persistence.jobs.find(job.id))
        assertEquals(JobStatus.PENDING, pending.status)
        assertEquals(1, pending.attempts)
        assertTrue(pending.runAt.isAfter(job.runAt))
        assertNull(persistence.transcripts.findBySession(sessionId))
    }

    @Test
    fun `finalize backs off while a session upload is pending and queues mix after completion`(@TempDir root: Path) =
        runBlocking {
            val key = newKey()
            val sessionId = key.sessionId
            val track = persistence.tracks.upsert(sessionId, key.userId, 1u)
            val spool = LocalSpool(root)
            spool.write(key, byteArrayOf(1, 2))
            val upload = persistence.jobs.enqueue(
                JobTypes.UPLOAD_SEGMENT, uploadPayload(key, track.id, 0, 0, 1),
                "UPLOAD_SEGMENT:$key", runAt = Instant.now().plusSeconds(3600), sessionId = sessionId,
            )
            assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.FINALIZING))
            val finalize = enqueueFinalize(ExportKey(key.guildId, key.channelId, sessionId, "mixed.ogg"))
            val handler = FinalizeRecordingHandler(persistence.sessions, persistence.jobs)

            assertTrue(persistence.jobs.hasOutstanding(sessionId, JobTypes.UPLOAD_SEGMENT))
            assertFalse(persistence.jobs.hasOutstanding(UUID.randomUUID(), JobTypes.UPLOAD_SEGMENT))
            assertEquals(finalize.id, runOneClaim(handler).single().id)
            val deferred = checkNotNull(persistence.jobs.find(finalize.id))
            assertEquals(JobStatus.PENDING, deferred.status)
            assertEquals(1, deferred.attempts)
            assertTrue(deferred.runAt.isAfter(finalize.runAt))
            assertEquals(JobStatus.PENDING, persistence.jobs.find(upload.id)?.status)
            assertEquals(RecordingStatus.FINALIZING, persistence.sessions.find(sessionId)?.status)
            assertFalse(persistence.jobs.hasOutstanding(sessionId, JobTypes.MIX_AUDIO))

            execute("UPDATE processing_jobs SET run_at = UTC_TIMESTAMP(3) + INTERVAL 1 HOUR WHERE type = 'FINALIZE_RECORDING'")
            execute("UPDATE processing_jobs SET run_at = UTC_TIMESTAMP(3) WHERE type = 'UPLOAD_SEGMENT'")
            S3SegmentStorage.open(s3Config, credentials).use { storage ->
                val uploader = UploadSegmentHandler(spool, storage, persistence)
                val uploadWithCheck = object : JobHandler by uploader {
                    override suspend fun handle(job: Job) {
                        assertEquals(JobStatus.RUNNING, persistence.jobs.find(upload.id)?.status)
                        assertTrue(persistence.jobs.hasOutstanding(sessionId, JobTypes.UPLOAD_SEGMENT))
                        uploader.handle(job)
                    }
                }
                assertEquals(upload.id, runOneClaim(uploadWithCheck).single().id)
            }
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(upload.id)?.status)
            assertFalse(persistence.jobs.hasOutstanding(sessionId, JobTypes.UPLOAD_SEGMENT))
            assertEquals(key.toString(), persistence.segments.listBySession(sessionId).single().objectKey)

            execute("UPDATE processing_jobs SET run_at = UTC_TIMESTAMP(3) WHERE type = 'FINALIZE_RECORDING'")
            assertEquals(finalize.id, runOneClaim(handler).single().id)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(finalize.id)?.status)
            assertEquals(RecordingStatus.PROCESSING, persistence.sessions.find(sessionId)?.status)
            val mix = persistence.jobs.claim("mix-assertion", Duration.ofMinutes(1)).single()
            assertEquals(JobTypes.MIX_AUDIO, mix.type)
            assertEquals(sessionId, mix.sessionId)
        }

    @Test
    fun `live transcription job accepts a payload that carries sessionId`(@TempDir root: Path) = runBlocking {
        assumeTrue(commandAvailable("ffmpeg"), "ffmpeg is required")
        val spool = LocalSpool(root)
        val key = newKey()
        val sessionId = key.sessionId
        val track = persistence.tracks.upsert(sessionId, key.userId, 1u)

        // 1 セグメント分の Opus パケットを書き出す（UPLOAD_SEGMENT は使わない）。
        val ogg = root.resolve("tone.ogg")
        runCommand(
            root, "ffmpeg", "-v", "error", "-f", "lavfi",
            "-i", "sine=frequency=440:sample_rate=48000:duration=1",
            "-c:a", "libopus", "-frame_duration", "20", ogg.toString(),
        )
        val packets = readOggPackets(ogg).drop(2).take(25)
        val bytes = ByteArrayOutputStream()
        OpusPackWriter(bytes).use { writer ->
            packets.forEachIndexed { index, payload ->
                writer.append(RecordedPacket(key.userId.toLong(), key.userId.toInt(), index, index * 960, index * 20L, 0, payload))
            }
        }
        spool.write(key, bytes.toByteArray())

        S3SegmentStorage.open(s3Config, credentials).use { storage ->
            storage.putIfAbsent(key, bytes.toByteArray())
            // UPLOAD_SEGMENT と同じく payload に sessionId を入れる（未知キーで失敗していた回帰）。
            val end = packets.size * 20L
            persistence.jobs.enqueue(
                JobTypes.TRANSCRIBE_SEGMENT,
                buildJsonObject {
                    put("sessionId", JsonPrimitive(sessionId.toString()))
                    put("objectKey", JsonPrimitive(key.toString()))
                    put("trackId", JsonPrimitive(track.id.toString()))
                    put("startMillis", JsonPrimitive(0L))
                    put("endMillis", JsonPrimitive(end))
                    put("packetCount", JsonPrimitive(packets.size.toLong()))
                },
                "${JobTypes.TRANSCRIBE_SEGMENT}:$key", runAt = Instant.EPOCH, sessionId = sessionId,
            )
            val fake = Transcriber { _, _, _ ->
                TranscriptionResult("こんにちは", "ja", 1.0, listOf(TranscriptionSegment(0, 500, "こんにちは")))
            }
            val job = runOneClaim(TranscribeSegmentHandler(persistence, storage, fake, "fake-model", "ja")).single()
            assertEquals(JobTypes.TRANSCRIBE_SEGMENT, job.type)
            assertEquals(JobStatus.COMPLETED, persistence.jobs.find(job.id)?.status)
        }
    }

    private suspend fun runOneClaim(vararg handlers: JobHandler): List<Job> {
        lateinit var loop: WorkerLoop
        lateinit var claimed: List<Job>
        val queue = object : JobLeaseQueue by persistence.jobs {
            override fun claim(owner: String, leaseDuration: Duration, limit: Int) =
                persistence.jobs.claim(owner, leaseDuration, limit).also {
                    claimed = it
                    loop.requestShutdown()
                }
        }
        loop = WorkerLoop(queue, handlers.toList(), WorkerLoopConfig(owner = "integration-worker"))
        withTimeout(30_000) { loop.run() }
        return claimed
    }

    private fun recordingHandlers(storage: S3SegmentStorage) = arrayOf(
        FinalizeRecordingHandler(persistence.sessions, persistence.jobs),
        MixAudioHandler(persistence, storage),
    )

    private fun recordingKey(): ExportKey {
        val guild = persistence.guilds.upsert(ULong.MAX_VALUE, "Guild")
        val channel = persistence.channels.upsert(guild.id, 2u, "Channel")
        val session = persistence.sessions.create(guild.id, channel.id)
        return ExportKey(guild.discordId, channel.discordId, session.id, "mixed.ogg")
    }

    private fun enqueueFinalize(key: ExportKey) = persistence.jobs.enqueue(
        JobTypes.FINALIZE_RECORDING,
        buildJsonObject { put("sessionId", JsonPrimitive(key.sessionId.toString())) },
        "FINALIZE_RECORDING:${key.sessionId}",
        runAt = Instant.EPOCH,
        sessionId = key.sessionId,
    )

    private fun s3Client() = S3Client {
        endpointUrl = Url.parse(checkNotNull(s3Config.endpoint))
        region = s3Config.region
        forcePathStyle = s3Config.forcePathStyle
        credentialsProvider = credentials
    }

    private fun writeTone(
        spool: LocalSpool, key: ExportKey, root: Path, user: ULong, frequency: Int, delayMillis: Long,
    ): List<Job> {
        val ogg = root.resolve("$user.ogg")
        runCommand(
            root, "ffmpeg", "-v", "error", "-f", "lavfi",
            "-i", "sine=frequency=$frequency:sample_rate=48000:duration=1",
            "-c:a", "libopus", "-frame_duration", "20", ogg.toString(),
        )
        // Skip the Opus headers and any encoder padding beyond the 50 audio frames.
        val payloads = readOggPackets(ogg).drop(2).take(50)
        assertEquals(50, payloads.size)
        return payloads.chunked(25).withIndex().toList().asReversed().map { (part, packets) ->
            val bytes = ByteArrayOutputStream()
            OpusPackWriter(bytes).use { writer ->
                packets.forEachIndexed { offset, payload ->
                    val index = part * 25 + offset
                    writer.append(RecordedPacket(user.toLong(), user.toInt(), index, index * 960, delayMillis + index * 20, 0, payload))
                }
            }
            val segment = if (part == 0) 2 else 1_000_000
            val segmentKey = ObjectKey(key.guildId, key.channelId, key.sessionId, user, segment)
            spool.write(segmentKey, bytes.toByteArray())
            val start = delayMillis + part * 500
            enqueue(segmentKey, start, start + packets.size * 20, packets.size.toLong())
        }
    }

    private fun assertMixedTones(root: Path, output: Path) {
        val decoded = root.resolve("mixed.pcm")
        runCommand(root, "ffmpeg", "-v", "error", "-i", output.toString(),
            "-ac", "1", "-ar", "48000", "-f", "f32le", decoded.toString())
        val pcm = ByteBuffer.wrap(Files.readAllBytes(decoded)).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()

        // Correlate a 200 ms window with the expected tone frequency.
        fun amplitude(startMillis: Int, frequency: Int): Double {
            val sampleCount = 9_600
            var real = 0.0
            var imaginary = 0.0
            for (index in 0 until sampleCount) {
                val phase = 2 * PI * frequency * index / 48_000
                val sample = pcm.get(startMillis * 48 + index)
                real += sample * cos(phase)
                imaginary += sample * sin(phase)
            }
            return 2 * hypot(real, imaginary) / sampleCount
        }

        assertTrue(amplitude(150, 440) > 0.02, "First speaker before overlap")
        assertTrue(amplitude(650, 440) > 0.02, "First speaker during overlap")
        assertTrue(amplitude(650, 880) > 0.02, "Second speaker during overlap")
        assertTrue(amplitude(1_150, 880) > 0.02, "Second speaker after overlap")
    }

    private fun readOggPackets(path: Path): List<ByteArray> = buildList {
        val buffer = ByteBuffer.wrap(Files.readAllBytes(path))
        val packet = ByteArrayOutputStream()
        while (buffer.hasRemaining()) {
            val header = ByteArray(27).also(buffer::get)
            assertEquals("OggS", header.decodeToString(0, 4))
            val segments = ByteArray(header[26].toInt() and 0xff).also(buffer::get)
            for (segment in segments) {
                val size = segment.toInt() and 0xff
                packet.write(ByteArray(size).also(buffer::get))
                if (size < 255) {
                    add(packet.toByteArray())
                    packet.reset()
                }
            }
        }
        assertEquals(0, packet.size())
    }

    private fun probe(root: Path, output: Path): Map<String, String> = runCommand(
        root, "ffprobe", "-v", "error", "-select_streams", "a:0",
        "-show_entries", "stream=codec_name,duration", "-of", "default=noprint_wrappers=1", output.toString(),
    ).lineSequence().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun commandAvailable(command: String): Boolean {
        val process = try {
            ProcessBuilder(command, "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (_: IOException) {
            return false
        }
        return try {
            process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
        } finally {
            if (process.isAlive) process.destroyForcibly().onExit().join()
        }
    }

    private fun runCommand(root: Path, vararg command: String): String {
        val stdout = root.resolve("command.stdout")
        val stderr = root.resolve("command.stderr")
        val process = ProcessBuilder(*command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "${command.first()} timed out")
            assertEquals(0, process.exitValue()) { Files.readString(stderr) }
            return Files.readString(stdout)
        } finally {
            if (process.isAlive) process.destroyForcibly().onExit().join()
        }
    }

    private fun enqueue(key: ObjectKey, start: Long = 0, end: Long = 0, packets: Long = 0): Job {
        val track = persistence.tracks.upsert(key.sessionId, key.userId, 1u)
        return persistence.jobs.enqueue(
            JobTypes.UPLOAD_SEGMENT, uploadPayload(key, track.id, start, end, packets),
            key.toString(), runAt = Instant.EPOCH,
        )
    }

    private fun uploadPayload(key: ObjectKey, trackId: UUID, start: Long, end: Long, packets: Long) = buildJsonObject {
        put("objectKey", JsonPrimitive(key.toString()))
        put("trackId", JsonPrimitive(trackId.toString()))
        put("startMillis", JsonPrimitive(start))
        put("endMillis", JsonPrimitive(end))
        put("packetCount", JsonPrimitive(packets))
    }

    private fun assertPermanentFailure(job: Job, error: String) {
        val failed = checkNotNull(persistence.jobs.find(job.id))
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals(1, failed.attempts)
        assertEquals(error, failed.lastError)
    }

    private fun count(sql: String): Long =
        DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    check(rows.next())
                    rows.getLong(1)
                }
            }
        }

    private fun execute(sql: String) {
        DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password).use { connection ->
            connection.createStatement().use { it.executeUpdate(sql) }
        }
    }

    private fun newKey(): ObjectKey {
        val recording = recordingKey()
        return ObjectKey(recording.guildId, recording.channelId, recording.sessionId, 3u, 1)
    }
}
