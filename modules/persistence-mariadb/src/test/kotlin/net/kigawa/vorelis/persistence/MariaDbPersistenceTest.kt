package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MariaDbPersistenceTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private val queue get() = persistence.jobs

    private val start = Instant.parse("2026-01-02T03:04:05.678Z")
    private val lease = Duration.ofMinutes(1)
    private val userId = ULong.MAX_VALUE

    @BeforeAll
    fun startMariaDb() {
        val dockerAvailable = DockerClientFactory.instance().isDockerAvailable
        if (!dockerAvailable) {
            assertFalse(dockerCliAvailable(), "Docker CLI can reach the daemon, but Testcontainers cannot")
        }
        assumeTrue(dockerAvailable, "Docker unavailable")
        container.start()
        assertTrue(tables().isEmpty(), "MariaDB test database should start empty")
        persistence = MariaDbPersistence.open(
            DatabaseConfig.fromEnvironment(
                mapOf(
                    "VORELIS_DB_HOST" to container.host,
                    "VORELIS_DB_PORT" to container.getMappedPort(3306).toString(),
                    "VORELIS_DB_NAME" to container.databaseName,
                    "VORELIS_DB_USER" to container.username,
                    "VORELIS_DB_PASSWORD" to container.password,
                ),
            ),
        )
    }

    @AfterAll
    fun stopMariaDb() {
        try {
            if (::persistence.isInitialized) persistence.close()
        } finally {
            container.stop()
        }
    }

    @BeforeEach
    fun clearJobs() {
        execute("DELETE FROM processing_jobs")
        execute("DELETE FROM recording_gaps")
    }

    @Test
    fun `migration creates all nineteen InnoDB tables in an empty database`() {
        val schema = tables()
        assertEquals(
            setOf(
                "guilds", "channels", "recording_policies", "recording_sessions", "recording_participants",
                "recording_consents", "recording_tracks", "recording_segments", "recording_gaps", "recording_exports",
                "processing_jobs", "recording_leases", "transcripts", "transcript_segments", "summaries", "audit_logs",
                "user_consents", "transcript_tracks", "chat_messages",
            ),
            schema.keys - "flyway_schema_history",
        )
        assertTrue(schema.filterKeys { it != "flyway_schema_history" }.values.all { (engine, collation) ->
            engine == "InnoDB" && collation.startsWith("utf8mb4_")
        })
        assertEquals(1L, count("SELECT COUNT(*) FROM flyway_schema_history WHERE version = '1' AND success"))
    }

    @Test
    fun `per-speaker replacement keeps other speakers, rebuilds text and ensure is idempotent`() {
        val sessionId = session(214u).id
        val transcripts = persistence.transcripts
        val id = transcripts.ensure(sessionId, "ja", "m1")
        assertEquals(id, transcripts.ensure(sessionId, "en", "m2"))
        val header = checkNotNull(transcripts.findBySession(sessionId))
        assertEquals("en", header.language)
        assertEquals("m2", header.model)
        assertNull(header.text)

        transcripts.replaceSegments(id, 1uL, listOf(TranscriptSegment(0, 100, "a1", 1uL), TranscriptSegment(600, 700, "a2", 1uL)))
        transcripts.replaceSegments(id, 2uL, listOf(TranscriptSegment(500, 600, "b1", 2uL)))
        transcripts.replaceSegments(id, 3uL, emptyList())
        assertEquals(2L, transcripts.listByUser(id, 1uL))
        assertEquals(1L, transcripts.listByUser(id, 2uL))
        assertEquals(0L, transcripts.listByUser(id, 3uL))
        assertEquals(3L, transcripts.completedTrackCount(id))

        transcripts.replaceSegments(id, 1uL, listOf(TranscriptSegment(0, 50, "a1x", 1uL)))
        assertEquals(1L, transcripts.listByUser(id, 1uL))
        assertEquals(1L, transcripts.listByUser(id, 2uL))
        assertEquals(3L, transcripts.completedTrackCount(id))

        transcripts.rebuildText(id)
        val rebuilt = checkNotNull(transcripts.findBySession(sessionId))
        assertEquals("a1x\nb1", rebuilt.text)
        assertEquals(0.6, rebuilt.durationSeconds)
        assertEquals(listOf(1uL, 2uL), rebuilt.segments.map { it.userId })
        // Other tests count transcript rows globally.
        execute("DELETE FROM transcript_segments")
        execute("DELETE FROM transcript_tracks")
        execute("DELETE FROM transcripts WHERE id = UNHEX(REPLACE('$id', '-', ''))")
    }

    @Test
    fun `transcript replacement is ordered and rolls back metadata and segments together`() {
        val sessionId = session(213u).id
        val transcripts = persistence.transcripts
        assertNull(transcripts.findBySession(sessionId))
        val id = transcripts.create(sessionId, null, "initial")
        val early = TranscriptSegment(10, 100, "early")
        val late = TranscriptSegment(200, 300, "late")
        transcripts.replaceSegments(id, listOf(late, early))
        assertEquals(listOf(early, late), transcripts.findBySession(sessionId)?.segments)

        assertEquals(id, transcripts.save(sessionId, "ja", "model", "transcription", 0.3, listOf(late, early)))
        val saved = checkNotNull(transcripts.findBySession(sessionId))
        assertEquals("ja", saved.language)
        assertEquals("model", saved.model)
        assertEquals("transcription", saved.text)
        assertEquals(0.3, saved.durationSeconds)
        assertEquals(listOf(early, late), saved.segments)

        assertThrows(SQLException::class.java) {
            transcripts.save(sessionId, "en", "broken", "invalid", null, listOf(TranscriptSegment(10, 5, "invalid")))
        }
        assertEquals(saved, transcripts.findBySession(sessionId))
        assertEquals(1L, count("SELECT COUNT(*) FROM transcripts WHERE session_id = UNHEX(REPLACE('$sessionId', '-', ''))"))
        assertEquals(2L, count("SELECT COUNT(*) FROM transcript_segments WHERE user_id IS NULL"))

        assertEquals(id, transcripts.save(sessionId, null, "model", "text only", null, emptyList()))
        val textOnly = checkNotNull(transcripts.findBySession(sessionId))
        assertEquals("text only", textOnly.text)
        assertNull(textOnly.durationSeconds)
        assertTrue(textOnly.segments.isEmpty())
        assertEquals(0L, count("SELECT COUNT(*) FROM transcript_segments"))
    }

    @Test
    fun `summary upsert replaces Markdown and model while preserving identity and creation time`() {
        val sessionId = session(214u).id
        val transcriptId = persistence.transcripts.save(sessionId, "ja", "stt", "確認しました", 1.0, emptyList())
        val summaries = persistence.summaries
        assertNull(summaries.findByTranscript(transcriptId))
        assertNull(summaries.findBySession(sessionId))

        summaries.upsert(transcriptId, "## 決定事項", "first-model")
        val first = checkNotNull(summaries.findBySession(sessionId))
        assertEquals(transcriptId, first.transcriptId)
        assertEquals("## 決定事項", first.markdown)
        assertEquals("first-model", first.model)

        summaries.upsert(transcriptId, "## 次アクション", "second-model")
        val second = checkNotNull(summaries.findByTranscript(transcriptId))
        assertEquals(first.copy(markdown = "## 次アクション", model = "second-model", updatedAt = second.updatedAt), second)
        assertFalse(second.updatedAt.isBefore(first.updatedAt))
        assertEquals(second, summaries.findBySession(sessionId))
        assertEquals(1L, count("SELECT COUNT(*) FROM summaries WHERE transcript_id = UNHEX(REPLACE('$transcriptId', '-', ''))"))
    }

    @Test
    fun `V5 retains the newest legacy summary and initializes its metadata`() {
        val url = "jdbc:mariadb://${container.host}:${container.getMappedPort(3306)}/summary_upgrade"
        DriverManager.getConnection(container.jdbcUrl, "root", container.password).use { connection ->
            connection.createStatement().use { it.executeUpdate("CREATE DATABASE summary_upgrade") }
        }
        Flyway.configure().dataSource(url, "root", container.password).target("4").load().migrate()
        val config = DatabaseConfig(container.host, container.getMappedPort(3306), "summary_upgrade", "root", container.password)
        val transcriptId = UUID.randomUUID()
        val guildId = UUID.randomUUID()
        val channelId = UUID.randomUUID()
        val recordingId = UUID.randomUUID()
        fun binary(id: UUID) = "UNHEX(REPLACE('$id', '-', ''))"

        DriverManager.getConnection(url, "root", container.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeUpdate("INSERT INTO guilds (id, discord_id, name) VALUES (${binary(guildId)}, 1, 'Guild')")
                statement.executeUpdate("""
                    INSERT INTO channels (id, guild_id, discord_id, name)
                    VALUES (${binary(channelId)}, ${binary(guildId)}, 2, 'Channel')
                """.trimIndent())
                statement.executeUpdate("""
                    INSERT INTO recording_sessions (id, guild_id, channel_id, status)
                    VALUES (${binary(recordingId)}, ${binary(guildId)}, ${binary(channelId)}, 'IDLE')
                """.trimIndent())
                statement.executeUpdate("""
                    INSERT INTO transcripts (id, session_id) VALUES (${binary(transcriptId)}, ${binary(recordingId)})
                """.trimIndent())
                statement.executeUpdate("""
                    INSERT INTO summaries (id, transcript_id, text, created_at) VALUES
                    (UNHEX('00000000000000000000000000000003'), ${binary(transcriptId)}, 'old', '2026-01-01 00:00:00'),
                    (UNHEX('00000000000000000000000000000001'), ${binary(transcriptId)}, 'tie', '2026-01-02 00:00:00'),
                    (UNHEX('00000000000000000000000000000002'), ${binary(transcriptId)}, 'retained', '2026-01-02 00:00:00')
                """.trimIndent())
            }
        }

        MariaDbPersistence.open(config).use { migrated ->
            val retained = checkNotNull(migrated.summaries.findBySession(recordingId))
            val created = Instant.parse("2026-01-02T00:00:00Z")
            assertEquals(UUID(0, 2), retained.id)
            assertEquals("retained", retained.markdown)
            assertEquals(created, retained.createdAt)
            assertEquals(created, retained.updatedAt)
            assertNull(retained.model)
        }
    }

    @Test
    fun `export registration retains the original row and uses case-sensitive object keys`() {
        val session = session(211u)
        val otherSession = session(212u)
        val key = "211/1211/${session.id}/exports/mixed.ogg"
        val saved = persistence.exports.register(session.id, "ogg", key, 42)
        assertEquals(session.id, saved.sessionId)
        assertNull(saved.trackId)
        assertEquals("ogg", saved.format)
        assertEquals(key, saved.objectKey)
        assertEquals(42L, saved.bytes)
        assertEquals(saved, persistence.exports.register(session.id, "ogg", key, 100))
        assertEquals(saved, persistence.exports.register(session.id, "opus", key, 100))
        assertEquals(listOf(saved), persistence.exports.listBySession(session.id))
        assertTrue(persistence.exports.listBySession(otherSession.id).isEmpty())

        val duplicate = assertThrows(SQLException::class.java) {
            execute("""
                INSERT INTO recording_exports (id, session_id, format, object_key, bytes)
                SELECT UNHEX(REPLACE(UUID(), '-', '')), session_id, format, object_key, bytes
                FROM recording_exports WHERE object_key = '$key'
            """.trimIndent())
        }
        assertEquals(1062, duplicate.errorCode)

        val caseVariant = persistence.exports.register(session.id, "ogg", key.replace("mixed", "Mixed"), 9)
        assertEquals(setOf(saved, caseVariant), persistence.exports.listBySession(session.id).toSet())
        val otherExport = persistence.exports.register(otherSession.id, "ogg", key, 11)
        assertEquals(listOf(otherExport), persistence.exports.listBySession(otherSession.id))
    }

    @Test
    fun `upsert guild and channel then create transition and list session`() {
        val guild = persistence.guilds.upsert(ULong.MAX_VALUE, "initial guild")
        val channel = persistence.channels.upsert(guild.id, ULong.MAX_VALUE - 1u, "initial channel")
        assertEquals(guild.copy(name = "renamed guild"), persistence.guilds.upsert(guild.discordId, "renamed guild"))
        assertEquals(guild.id, persistence.guilds.findByDiscordId(guild.discordId)!!.id)
        assertEquals("renamed guild", persistence.guilds.find(guild.id)!!.name)
        assertEquals(
            channel.copy(name = "renamed channel"),
            persistence.channels.upsert(guild.id, channel.discordId, "renamed channel"),
        )
        assertEquals(channel.id, persistence.channels.findByDiscordId(channel.discordId)!!.id)
        assertEquals("renamed channel", persistence.channels.find(channel.id)!!.name)

        val session = persistence.sessions.create(guild.id, channel.id)
        assertEquals(RecordingStatus.IDLE, session.status)
        assertNull(session.startedAt)
        assertTrue(persistence.sessions.transition(session.id, RecordingStatus.IDLE, RecordingStatus.CONNECTING))
        assertFalse(persistence.sessions.transition(session.id, RecordingStatus.IDLE, RecordingStatus.FAILED))
        assertTrue(persistence.sessions.transition(session.id, RecordingStatus.CONNECTING, RecordingStatus.RECORDING))
        assertTrue(persistence.sessions.setStartedAt(session.id, start.plusNanos(123_456)))
        assertTrue(persistence.sessions.setEndedAt(session.id, start.plusSeconds(2)))

        val saved = persistence.sessions.find(session.id)!!
        assertEquals(RecordingStatus.RECORDING, saved.status)
        assertEquals(start, saved.startedAt)
        assertEquals(start.plusSeconds(2), saved.endedAt)
        assertEquals(listOf(saved), persistence.sessions.listByGuild(guild.id))
    }

    @Test
    fun `rejoin creates a distinct row and track retains its maximum sequence`() {
        val session = session(202u)
        val first = persistence.participants.join(session.id, userId, start)
        assertTrue(persistence.participants.leave(first, start.plusSeconds(1)))
        assertFalse(persistence.participants.leave(first, start.plusSeconds(2)))
        val second = persistence.participants.join(session.id, userId, start.plusSeconds(3))
        assertNotEquals(first, second)
        assertEquals(2L, count("SELECT COUNT(*) FROM recording_participants"))

        val track = persistence.tracks.upsert(session.id, userId, UInt.MAX_VALUE, "Tester")
        assertEquals(UInt.MAX_VALUE, track.ssrc)
        assertEquals("Tester", track.displayName)
        assertTrue(persistence.tracks.updateLastSequence(track.id, 9))
        assertFalse(persistence.tracks.updateLastSequence(track.id, 8))
        // 名前を渡さない再 upsert は既存の表示名を消さない（先に名前が取れなかった場合に備える）。
        assertEquals(track.copy(lastSeqNo = 9), persistence.tracks.upsert(session.id, userId, UInt.MAX_VALUE))
        // 名前を渡した再 upsert は表示名を更新する。
        assertEquals(
            track.copy(lastSeqNo = 9, displayName = "Renamed"),
            persistence.tracks.upsert(session.id, userId, UInt.MAX_VALUE, "Renamed"),
        )
        persistence.gaps.record(session.id, track.id, 20, 40)
        assertEquals(1L, count("SELECT COUNT(*) FROM recording_gaps WHERE start_millis = 20 AND end_millis = 40"))
    }

    @Test
    fun `session-level gaps have a NULL track and a reason and each disconnect is its own row`() {
        val session = session(205u)
        val first = persistence.gaps.recordSessionGap(session.id, 1_000, 3_000, "voice.disconnected")
        val second = persistence.gaps.recordSessionGap(session.id, 9_000, 9_500, "voice.disconnected")
        assertNotEquals(first, second)
        assertEquals(
            2L,
            count("SELECT COUNT(*) FROM recording_gaps WHERE track_id IS NULL AND reason = 'voice.disconnected'"),
        )
        // Track-level gaps keep working and default the reason.
        val track = persistence.tracks.upsert(session.id, userId, 11u)
        persistence.gaps.record(session.id, track.id, 21, 41)
        assertEquals(1L, count("SELECT COUNT(*) FROM recording_gaps WHERE track_id IS NOT NULL AND reason = 'unknown'"))
    }

    @Test
    fun `listBySession returns only that session's gaps ordered by start with nullable track`() {
        val session = session(231u)
        val other = session(232u)
        assertEquals(emptyList<Gap>(), persistence.gaps.listBySession(session.id))
        val track = persistence.tracks.upsert(session.id, userId, 31u)
        val late = persistence.gaps.recordSessionGap(session.id, 9_000, 9_500, "voice.disconnected")
        val early = persistence.gaps.recordTrackGap(session.id, track.id, 1_000, 1_040, "packet.loss")
        persistence.gaps.recordSessionGap(other.id, 0, 5, "voice.disconnected")
        val gaps = persistence.gaps.listBySession(session.id)
        assertEquals(
            listOf(
                Gap(early, track.id, 1_000, 1_040, "packet.loss"),
                Gap(late, null, 9_000, 9_500, "voice.disconnected"),
            ),
            gaps,
        )
        assertEquals(GapSummary(2, 540, 500), gaps.summarize())
        assertEquals(GapSummary(0, 0, 0), emptyList<Gap>().summarize())
    }

    @Test
    fun `track gaps keep the track and reason and widen an empty range by 1 ms`() {
        val session = session(207u)
        val track = persistence.tracks.upsert(session.id, userId, 12u)
        persistence.gaps.recordTrackGap(session.id, track.id, 100, 400, "packet.loss")
        persistence.gaps.recordTrackGap(session.id, track.id, 900, 900, "packet.loss")
        assertEquals(1L, count("SELECT COUNT(*) FROM recording_gaps WHERE track_id IS NOT NULL AND reason = 'packet.loss' AND start_millis = 100 AND end_millis = 400"))
        assertEquals(1L, count("SELECT COUNT(*) FROM recording_gaps WHERE reason = 'packet.loss' AND start_millis = 900 AND end_millis = 901"))
        assertThrows(Exception::class.java) { persistence.gaps.recordTrackGap(session.id, track.id, 5, 4, "packet.loss") }
        assertThrows(Exception::class.java) { persistence.gaps.recordTrackGap(session.id, UUID.randomUUID(), 1, 2, "packet.loss") }
        assertThrows(Exception::class.java) { persistence.gaps.recordTrackGap(session.id, track.id, 1, 2, " ") }
    }

    @Test
    fun `session-level gaps still reject empty ranges unknown sessions and bad reasons`() {
        val session = session(206u)
        assertThrows(Exception::class.java) { persistence.gaps.recordSessionGap(session.id, 5, 5, "voice.disconnected") }
        assertThrows(Exception::class.java) { persistence.gaps.recordSessionGap(UUID.randomUUID(), 1, 2, "voice.disconnected") }
        assertThrows(IllegalArgumentException::class.java) { persistence.gaps.recordSessionGap(session.id, 1, 2, "") }
        assertThrows(IllegalArgumentException::class.java) { persistence.gaps.recordSessionGap(session.id, 1, 2, "x".repeat(65)) }
        assertEquals(0L, count("SELECT COUNT(*) FROM recording_gaps"))
    }

    @Test
    fun `segments list by session and sequence with track users and original metadata`() {
        val session = session(203u)
        val otherSession = session(204u)
        val track = persistence.tracks.upsert(session.id, userId, 7u)
        val otherTrack = persistence.tracks.upsert(session.id, 42u, 8u)
        val unrelatedTrack = persistence.tracks.upsert(otherSession.id, userId, 7u)
        val first = SegmentMetadata(session.id, track.id, 1, "tracks/1.opuspack", 12, 1024, 0, 240)
        val second = SegmentMetadata(session.id, otherTrack.id, 2, "tracks/2.opuspack", 8, 768, 120, 280)
        val last = first.copy(seqNo = 10, objectKey = "tracks/10.opuspack", startMillis = 240, endMillis = 480)

        assertTrue(persistence.segments.listBySession(session.id).isEmpty())
        persistence.segments.register(last)
        persistence.segments.register(second)
        val id = persistence.segments.register(first)
        persistence.segments.register(first.copy(sessionId = otherSession.id, trackId = unrelatedTrack.id))
        assertEquals(id, persistence.segments.register(first.copy(objectKey = "different", bytes = 5)))
        assertEquals(
            listOf(
                StoredSegment(userId, 1, "tracks/1.opuspack", 1024, 0, 240, 12),
                StoredSegment(42u, 2, "tracks/2.opuspack", 768, 120, 280, 8),
                StoredSegment(userId, 10, "tracks/10.opuspack", 1024, 240, 480, 12),
            ),
            persistence.segments.listBySession(session.id),
        )
        assertEquals(first.objectKey, persistence.segments.findObjectKey(session.id, track.id, first.seqNo))
        assertNull(persistence.segments.findObjectKey(session.id, otherTrack.id, first.seqNo))
    }

    @Test
    fun `duplicate enqueue preserves original job and compares keys byte for byte`() {
        val payload = Json.parseToJsonElement("""{"segment":"録音","packets":[1,2]}""")
        val first = queue.enqueue(JobTypes.UPLOAD_SEGMENT, payload, "Segment")
        val duplicate = queue.enqueue("NEW_TYPE", JsonPrimitive(false), "Segment", start)
        assertEquals(payload, first.payload)
        assertEquals(first, duplicate)
        assertEquals(1L, count("SELECT COUNT(*) FROM processing_jobs"))
        assertNotEquals(first.id, enqueue("segment").id)
        assertNotEquals(first.id, enqueue("Segment ").id)
    }

    @Test
    fun `listBySession filters job types and orders by schedule`() {
        val session = UUID.randomUUID()
        val later = queue.enqueue(JobTypes.GENERATE_SUMMARY, JsonPrimitive("b"), "list-later", start.plusSeconds(60), sessionId = session)
        val earlier = queue.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive("a"), "list-earlier", start, sessionId = session)
        queue.enqueue(JobTypes.UPLOAD_SEGMENT, JsonPrimitive("c"), "list-other", start, sessionId = UUID.randomUUID())

        val jobs = queue.listBySession(session)
        assertEquals(listOf(earlier.id, later.id), jobs.map { it.id })

        val pipeline = queue.listBySession(session, listOf(JobTypes.GENERATE_SUMMARY))
        assertEquals(listOf(later.id), pipeline.map { it.id })
        assertTrue(queue.listBySession(UUID.randomUUID()).isEmpty())
    }

    @Test
    fun `second worker claims the next job before the first worker releases its locks`() {
        val first = enqueue("first", start)
        val second = enqueue("second", start.plusSeconds(1))
        val database = Database.connect(getNewConnection = ::connection)
        val workerQueue = JobQueue(database)
        val firstLocked = CountDownLatch(1)
        val secondFinished = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)

        try {
            val a = workers.submit<Job> {
                transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED, db = database) {
                    val claimed = workerQueue.claim("worker-a", lease).single()
                    firstLocked.countDown()
                    check(secondFinished.await(10, SECONDS)) { "Second claim blocked on the first transaction" }
                    claimed
                }
            }
            val b = workers.submit<Job> {
                check(firstLocked.await(10, SECONDS)) { "First worker did not acquire its lock" }
                try {
                    queue.claim("worker-b", lease).single()
                } finally {
                    secondFinished.countDown()
                }
            }

            val claimedB = b.get(15, SECONDS)
            val claimedA = a.get(15, SECONDS)
            assertEquals(first.id, claimedA.id)
            assertEquals(second.id, claimedB.id)
            assertEquals(1, claimedA.attempts)
            assertEquals(1, claimedB.attempts)
            assertTrue(queue.complete(claimedA))
            assertTrue(queue.complete(claimedB))
            assertFalse(queue.complete(claimedA))
            assertEquals(JobStatus.COMPLETED, queue.find(first.id)!!.status)
        } finally {
            workers.shutdownNow()
            try {
                check(workers.awaitTermination(15, SECONDS))
            } finally {
                TransactionManager.closeAndUnregister(database)
            }
        }
    }

    @Test
    fun `expired lease is reclaimed and an old attempt cannot complete or fail it`() {
        val job = enqueue("recover")
        val first = queue.claim("same-owner", lease).single()
        assertTrue(queue.claim("second-worker", lease).isEmpty())
        expireLeases()
        assertFalse(queue.complete(first))
        val reclaimed = queue.claim("same-owner", lease).single()
        assertEquals(job.id, reclaimed.id)
        assertEquals(2, reclaimed.attempts)
        assertTrue(reclaimed.leaseUntil!! > first.leaseUntil!!.minusSeconds(1))
        assertFalse(queue.complete(first))
        assertFalse(queue.fail(first, "stale"))
        assertTrue(queue.complete(reclaimed))
    }

    @Test
    fun `renew extends an active lease only for the current owner and attempt`() {
        val enqueued = enqueue("renew")
        val first = queue.claim("worker-a", lease).single()
        assertFalse(queue.renewLease(first.copy(owner = "worker-b"), lease))
        assertEquals(first.leaseUntil, queue.find(enqueued.id)?.leaseUntil)
        assertTrue(queue.renewLease(first, lease.multipliedBy(2)))
        val extended = checkNotNull(queue.find(enqueued.id)?.leaseUntil)
        assertTrue(extended > first.leaseUntil!!)
        assertTrue(queue.renewLease(first, Duration.ofMillis(1)))
        assertEquals(extended, queue.find(enqueued.id)?.leaseUntil)

        expireLeases()
        assertFalse(queue.renewLease(first, lease))
        val reclaimed = queue.claim("worker-a", lease).single()
        assertEquals(2, reclaimed.attempts)
        assertFalse(queue.renewLease(first, lease))
        assertTrue(queue.renewLease(reclaimed, lease.multipliedBy(2)))
    }

    @Test
    fun `permanent failure checks ownership and ends the job on its first attempt`() {
        val enqueued = enqueue("permanent")
        val first = queue.claim("worker-a", lease).single()
        assertFalse(queue.failPermanently(first.copy(owner = "worker-b"), "not owned"))
        assertFalse(queue.failPermanently(first.copy(attempts = 0), "stale attempt"))
        assertTrue(queue.failPermanently(first, "Unsupported job type"))
        val failed = checkNotNull(queue.find(enqueued.id))
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals("Unsupported job type", failed.lastError)
        assertEquals(1, failed.attempts)
        assertNull(failed.owner)
        assertNull(failed.leaseUntil)
        assertTrue(queue.claim("worker-b", lease).isEmpty())
    }

    @Test
    fun `an expired final attempt becomes failed and does not block the next job`() {
        val exhausted = enqueue("exhausted", start, maxAttempts = 1)
        val next = enqueue("next", start.plusSeconds(1))
        assertEquals(exhausted.id, queue.claim("worker-a", lease).single().id)
        expireLeases()

        assertEquals(next.id, queue.claim("worker-b", lease).single().id)
        val failed = queue.find(exhausted.id)!!
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals(1, failed.attempts)
        assertNull(failed.owner)
        assertNull(failed.leaseUntil)
    }

    @Test
    fun `fail backs off exponentially and marks final attempt failed`() {
        val job = enqueue("retry", maxAttempts = 3)
        for (seconds in listOf(5L, 10L)) {
            val claim = queue.claim("worker", lease).single()
            val before = databaseNow()
            assertTrue(queue.fail(claim, "retry"))
            val after = databaseNow()
            val pending = queue.find(job.id)!!
            assertEquals(JobStatus.PENDING, pending.status)
            assertEquals("retry", pending.lastError)
            assertNull(pending.owner)
            assertNull(pending.leaseUntil)
            assertTrue(pending.runAt in before.plusSeconds(seconds)..after.plusSeconds(seconds))
            assertTrue(queue.claim("worker", lease).isEmpty())
            execute("UPDATE processing_jobs SET run_at = UTC_TIMESTAMP(3)")
        }

        val last = queue.claim("worker", lease).single()
        assertEquals(3, last.attempts)
        assertTrue(queue.fail(last, "permanent"))
        val failed = queue.find(job.id)!!
        assertEquals(JobStatus.FAILED, failed.status)
        assertEquals("permanent", failed.lastError)
        assertNull(failed.leaseUntil)
        assertTrue(queue.claim("worker", lease).isEmpty())
    }

    @Test
    fun `empty transcription does not enqueue a summary job`() {
        val sessionId = session(240u).id
        persistence.saveTranscript(sessionId, "ja", "model", "  \n ", 0.1, emptyList(), summaryEnabled = true)
        assertFalse(queue.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))
        deleteTranscripts(sessionId)
    }

    @Test
    fun `speech transcription enqueues one summary job`() {
        val sessionId = session(241u).id
        persistence.saveTranscript(
            sessionId, "ja", "model", "こんにちは", 1.0,
            listOf(TranscriptSegment(0, 1000, "こんにちは")), summaryEnabled = true,
        )
        assertTrue(queue.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))
        deleteTranscripts(sessionId)
    }

    @Test
    fun `silent per-speaker tracks do not enqueue a summary job`() {
        val sessionId = session(242u).id
        val completed = persistence.saveTrackTranscript(
            sessionId, 1uL, "ja", "model", emptyList(), 1, summaryEnabled = true,
        )
        assertTrue(completed)
        assertFalse(queue.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))
        deleteTranscripts(sessionId)
    }

    @Test
    fun `live segment accumulates windows and enqueues one provisional summary`() {
        val sessionId = session(243u).id
        persistence.saveLiveSegment(
            sessionId, 1uL, 0, 60_000, "ja", "model",
            listOf(TranscriptSegment(0, 1_000, "あ", 1uL)), summaryLiveEnabled = true, segmentSeqNo = 1,
        )
        assertEquals(listOf("あ"), checkNotNull(persistence.transcripts.findBySession(sessionId)).segments.map { it.text })
        assertTrue(queue.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))
        // 同じ窓の再送は収束し、別話者の窓は追加される。要約の実行中は追加投入しない。
        persistence.saveLiveSegment(
            sessionId, 1uL, 0, 60_000, "ja", "model",
            listOf(TranscriptSegment(0, 1_000, "あ'", 1uL)), summaryLiveEnabled = true, segmentSeqNo = 1,
        )
        persistence.saveLiveSegment(
            sessionId, 2uL, 0, 60_000, "ja", "model",
            listOf(TranscriptSegment(500, 1_500, "い", 2uL)), summaryLiveEnabled = true, segmentSeqNo = 1,
        )
        assertEquals(
            listOf("あ'", "い"),
            checkNotNull(persistence.transcripts.findBySession(sessionId)).segments.map { it.text },
        )
        assertEquals(1L, count("SELECT COUNT(*) FROM processing_jobs WHERE type = 'GENERATE_SUMMARY'"))
        deleteTranscripts(sessionId)
    }

    @Test
    fun `counts only processing sessions that have no queued job`() {
        val before = persistence.sessions.countStuckProcessing()
        val session = session(245u)
        assertTrue(persistence.sessions.transition(session.id, RecordingStatus.IDLE, RecordingStatus.PROCESSING))
        assertEquals(before + 1, persistence.sessions.countStuckProcessing())

        val job = queue.enqueue(
            JobTypes.MIX_AUDIO, JsonPrimitive(session.id.toString()), "MIX_AUDIO:${session.id}", sessionId = session.id,
        )
        assertEquals(before, persistence.sessions.countStuckProcessing())

        val claimed = queue.claim("owner", lease).single { it.id == job.id }
        assertEquals(before, persistence.sessions.countStuckProcessing())

        assertTrue(queue.failPermanently(claimed, "boom"))
        assertEquals(before + 1, persistence.sessions.countStuckProcessing())

        // FINALIZING with no job left is stuck too (a permanently failed finalize job strands it).
        val finalizing = session(246u)
        assertTrue(persistence.sessions.transition(finalizing.id, RecordingStatus.IDLE, RecordingStatus.FINALIZING))
        assertEquals(before + 2, persistence.sessions.countStuckProcessing())
        queue.enqueue(
            JobTypes.FINALIZE_RECORDING, JsonPrimitive(finalizing.id.toString()),
            "FINALIZE_RECORDING:${finalizing.id}", sessionId = finalizing.id,
        )
        assertEquals(before + 1, persistence.sessions.countStuckProcessing())
    }

    @Test
    fun `countSilentSessions picks completed sessions with tracks but no segments`() {
        val before = persistence.sessions.countSilentSessions()
        // Tracks without any stored audio: the capture was lost.
        val silent = session(247u)
        assertTrue(persistence.sessions.transition(silent.id, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        val track = persistence.tracks.upsert(silent.id, 7u, 1u)
        assertEquals(before + 1, persistence.sessions.countSilentSessions())

        // A stored segment clears the flag …
        persistence.segments.register(
            SegmentMetadata(silent.id, track.id, 0, "obj", 10, 100, 0, 1000),
        )
        assertEquals(before, persistence.sessions.countSilentSessions())

        // … as do a missing track and a non-terminal status.
        val trackless = session(248u)
        assertTrue(persistence.sessions.transition(trackless.id, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        assertEquals(before, persistence.sessions.countSilentSessions())
        val processing = session(249u)
        assertTrue(persistence.sessions.transition(processing.id, RecordingStatus.IDLE, RecordingStatus.PROCESSING))
        persistence.tracks.upsert(processing.id, 7u, 1u)
        assertEquals(before, persistence.sessions.countSilentSessions())

        // Batch counts back the list flags.
        assertEquals(mapOf(silent.id to 1L), persistence.segments.countBySessions(listOf(silent.id, trackless.id)))
        assertEquals(
            mapOf(silent.id to 1L, processing.id to 1L),
            persistence.tracks.countBySessions(listOf(silent.id, trackless.id, processing.id)),
        )
        assertEquals(emptyMap<UUID, Long>(), persistence.segments.countBySessions(emptyList()))
    }

    @Test
    fun `countIncompleteSessions picks terminal sessions with permanently failed jobs`() {
        val before = persistence.sessions.countIncompleteSessions()
        // A completed session whose summary job died: the artifact is missing.
        val incomplete = session(250u)
        assertTrue(persistence.sessions.transition(incomplete.id, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        val enqueued = queue.enqueue(
            JobTypes.GENERATE_SUMMARY, JsonPrimitive("incomplete"), "incomplete-summary",
            sessionId = incomplete.id,
        )
        val claimed = queue.claim("worker-a", lease, 10).single { it.id == enqueued.id }
        assertTrue(queue.failPermanently(claimed, "LLM 500"))
        assertEquals(before + 1, persistence.sessions.countIncompleteSessions())

        // The batch backs the list flag, and the filter narrows the list …
        assertEquals(setOf(incomplete.id), persistence.sessions.failedJobs(listOf(incomplete.id)))
        assertEquals(emptySet<UUID>(), persistence.sessions.failedJobs(emptyList()))
        val guildId = incomplete.guildId
        val filtered = persistence.sessions.listByGuild(guildId, 100, 0, null, null, failedJobs = true)
        assertTrue(filtered.any { it.id == incomplete.id })
        val rest = persistence.sessions.listByGuild(guildId, 100, 0, null, null, failedJobs = false)
        assertTrue(rest.none { it.id == incomplete.id })

        // … while a FAILED status session with a dead job counts too …
        val failed = session(251u)
        assertTrue(persistence.sessions.transition(failed.id, RecordingStatus.IDLE, RecordingStatus.FAILED))
        val enqueuedFailed = queue.enqueue(
            JobTypes.MIX_AUDIO, JsonPrimitive("failed"), "failed-mix", sessionId = failed.id,
        )
        val claimedFailed = queue.claim("worker-a", lease, 10).single { it.id == enqueuedFailed.id }
        assertTrue(queue.failPermanently(claimedFailed, "ffmpeg"))
        assertEquals(before + 2, persistence.sessions.countIncompleteSessions())

        // … but a still-processing session does not: stuck owns that range.
        val processing = session(252u)
        assertTrue(persistence.sessions.transition(processing.id, RecordingStatus.IDLE, RecordingStatus.PROCESSING))
        val enqueuedProcessing = queue.enqueue(
            JobTypes.TRANSCRIBE_AUDIO, JsonPrimitive("processing"), "processing-stt", sessionId = processing.id,
        )
        val claimedProcessing = queue.claim("worker-a", lease, 10).single { it.id == enqueuedProcessing.id }
        assertTrue(queue.failPermanently(claimedProcessing, "STT 500"))
        assertEquals(before + 2, persistence.sessions.countIncompleteSessions())
        // The batch still reports it, so the list row can warn while it drains.
        assertEquals(
            setOf(incomplete.id, failed.id, processing.id),
            persistence.sessions.failedJobs(listOf(incomplete.id, failed.id, processing.id)),
        )

        // A per-segment failure does not count: when the final pipeline succeeded, the artifacts
        // are complete (the 2026-12-05..08 sessions with live-transcription failures).
        val segmentOnly = session(253u)
        assertTrue(persistence.sessions.transition(segmentOnly.id, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        val enqueuedSegment = queue.enqueue(
            JobTypes.TRANSCRIBE_SEGMENT, JsonPrimitive("segment"), "segment-stt", sessionId = segmentOnly.id,
        )
        val claimedSegment = queue.claim("worker-a", lease, 10).single { it.id == enqueuedSegment.id }
        assertTrue(queue.failPermanently(claimedSegment, "Lease expired on the final attempt"))
        assertEquals(before + 2, persistence.sessions.countIncompleteSessions())
        assertEquals(
            setOf(incomplete.id, failed.id, processing.id),
            persistence.sessions.failedJobs(listOf(incomplete.id, failed.id, processing.id, segmentOnly.id)),
        )

        // 成果物が揃っているなら incomplete ではない: FAILED 行だけ残った false positive
        // （2026-12-20 の d5f22472 — 議事録は生成済みで GENERATE_SUMMARY の 1 行だけ FAILED）。
        val artifactReady = session(254u)
        assertTrue(persistence.sessions.transition(artifactReady.id, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        val readyTranscript = persistence.transcripts.save(
            artifactReady.id, "ja", "model", "text", 1.0, listOf(TranscriptSegment(0, 1, "hello")),
        )
        persistence.summaries.upsert(readyTranscript, "# summary", "model")
        val enqueuedReady = queue.enqueue(
            JobTypes.GENERATE_SUMMARY, JsonPrimitive("ready"), "ready-summary", sessionId = artifactReady.id,
        )
        val claimedReady = queue.claim("worker-a", lease, 10).single { it.id == enqueuedReady.id }
        assertTrue(queue.failPermanently(claimedReady, "LLM 500"))
        assertEquals(before + 2, persistence.sessions.countIncompleteSessions())
        assertEquals(
            emptySet<UUID>(),
            persistence.sessions.failedJobs(listOf(artifactReady.id)),
        )
    }

    @Test
    fun `stuckProcessing picks only sessions past the cutoff with no job left to run`() {
        val cutoff = Instant.parse("2026-11-27T09:00:00Z")
        fun processing(endedAt: Instant?): RecordingSession {
            val created = session(301u)
            assertTrue(persistence.sessions.transition(created.id, RecordingStatus.IDLE, RecordingStatus.PROCESSING))
            // The table checks that ended_at cannot precede started_at, so pin the start first.
            endedAt?.let {
                assertTrue(persistence.sessions.setStartedAt(created.id, it.minusSeconds(600)))
                assertTrue(persistence.sessions.setEndedAt(created.id, it))
            }
            return checkNotNull(persistence.sessions.find(created.id))
        }

        val stuck = processing(cutoff.minusSeconds(600)).id
        val tooRecent = processing(cutoff.plusSeconds(60)).id
        val noEnd = processing(null).id
        val withJob = processing(cutoff.minusSeconds(600)).id
        val job = queue.enqueue(
            JobTypes.MIX_AUDIO, JsonPrimitive(withJob.toString()), "MIX_AUDIO:$withJob", sessionId = withJob,
        )

        // The queued job keeps it alive; a recent or missing end time is not stuck yet.
        assertEquals(setOf(stuck), persistence.sessions.stuckProcessing(listOf(stuck, tooRecent, noEnd, withJob), cutoff))

        assertTrue(queue.complete(queue.claim("owner", lease).single { it.id == job.id }))
        assertEquals(setOf(stuck, withJob), persistence.sessions.stuckProcessing(listOf(stuck, tooRecent, noEnd, withJob), cutoff))

        // Sessions outside the candidate list are never reported.
        val other = processing(cutoff.minusSeconds(600)).id
        assertFalse(persistence.sessions.stuckProcessing(listOf(stuck), cutoff).contains(other))
        assertEquals(emptySet<UUID>(), persistence.sessions.stuckProcessing(emptyList(), cutoff))
    }

    @Test
    fun `listByGuild with a stuck cutoff filters like stuckProcessing and keeps paging`() {
        val cutoff = Instant.parse("2026-11-27T09:00:00Z")
        val guild = persistence.guilds.upsert(302u, "Guild")
        val channel = persistence.channels.upsert(guild.id, 1302u, "Channel")
        fun recording(status: RecordingStatus, endedAt: Instant?): UUID {
            val id = persistence.sessions.create(guild.id, channel.id).id
            assertTrue(persistence.sessions.transition(id, RecordingStatus.IDLE, status))
            endedAt?.let {
                assertTrue(persistence.sessions.setStartedAt(id, it.minusSeconds(600)))
                assertTrue(persistence.sessions.setEndedAt(id, it))
            }
            return id
        }

        val stuck = recording(RecordingStatus.PROCESSING, cutoff.minusSeconds(600))
        val tooRecent = recording(RecordingStatus.FINALIZING, cutoff.plusSeconds(60))
        val busy = recording(RecordingStatus.PROCESSING, cutoff.minusSeconds(600))
        queue.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive(busy.toString()), "MIX_AUDIO:$busy", sessionId = busy)
        val live = recording(RecordingStatus.RECORDING, null)
        val completed = recording(RecordingStatus.COMPLETED, cutoff.minusSeconds(600))
        val all = setOf(stuck, tooRecent, busy, live, completed)

        // Without a cutoff the behaviour is unchanged: every session of the guild is returned.
        assertEquals(all, persistence.sessions.listByGuild(guild.id, 10, 0, null, null).map { it.id }.toSet())
        // With stuck=true only post-processing that ended long ago with nothing queued remains:
        // busy still has a job, tooRecent is inside the window, live and completed are not processing.
        assertEquals(
            setOf(stuck),
            persistence.sessions.listByGuild(guild.id, 10, 0, null, null, true, cutoff).map { it.id }.toSet(),
        )
        assertEquals(
            setOf(stuck),
            persistence.sessions.listByGuild(
                guild.id, 10, 0, setOf(RecordingStatus.PROCESSING, RecordingStatus.FINALIZING), null, true, cutoff,
            ).map { it.id }.toSet(),
        )
        // Widening the window makes the recently finished session qualify too.
        assertEquals(
            setOf(stuck, tooRecent),
            persistence.sessions.listByGuild(
                guild.id, 10, 0, setOf(RecordingStatus.PROCESSING, RecordingStatus.FINALIZING), null,
                true, cutoff.plusSeconds(3600),
            ).map { it.id }.toSet(),
        )
        // stuck=false is the complement and must keep sessions whose ended_at is NULL (still recording).
        assertEquals(
            all - stuck,
            persistence.sessions.listByGuild(guild.id, 10, 0, null, null, false, cutoff).map { it.id }.toSet(),
        )
        assertEquals(
            emptyList<RecordingSession>(),
            persistence.sessions.listByGuild(guild.id, 10, 0, emptySet(), null, true, cutoff),
        )
    }

    @Test
    fun `listStuck spans guilds, keeps only stalled post-processing, and orders by end time`() {
        val cutoff = Instant.parse("2026-11-27T09:00:00Z")
        val guildA = persistence.guilds.upsert(303u, "Guild A")
        val guildB = persistence.guilds.upsert(304u, "Guild B")
        val other = persistence.guilds.upsert(305u, "Other")
        val channelA = persistence.channels.upsert(guildA.id, 1303u, "Channel A")
        val channelB = persistence.channels.upsert(guildB.id, 1304u, "Channel B")
        val channelOther = persistence.channels.upsert(other.id, 1305u, "Channel Other")
        fun recording(guild: UUID, channel: UUID, status: RecordingStatus, endedAt: Instant?): UUID {
            val id = persistence.sessions.create(guild, channel).id
            assertTrue(persistence.sessions.transition(id, RecordingStatus.IDLE, status))
            endedAt?.let {
                assertTrue(persistence.sessions.setStartedAt(id, it.minusSeconds(600)))
                assertTrue(persistence.sessions.setEndedAt(id, it))
            }
            return id
        }

        // Oldest end first across the requested guilds.
        val oldest = recording(guildA.id, channelA.id, RecordingStatus.PROCESSING, cutoff.minusSeconds(1200))
        val newer = recording(guildB.id, channelB.id, RecordingStatus.FINALIZING, cutoff.minusSeconds(600))
        // Not qualifying: inside the window, still running, finished, or busy with a job.
        val tooRecent = recording(guildA.id, channelA.id, RecordingStatus.PROCESSING, cutoff.plusSeconds(60))
        val noEnd = recording(guildA.id, channelA.id, RecordingStatus.FINALIZING, null)
        val completed = recording(guildA.id, channelA.id, RecordingStatus.COMPLETED, cutoff.minusSeconds(1200))
        val busy = recording(guildB.id, channelB.id, RecordingStatus.PROCESSING, cutoff.minusSeconds(1200))
        queue.enqueue(JobTypes.MIX_AUDIO, JsonPrimitive(busy.toString()), "MIX_AUDIO:$busy", sessionId = busy)
        // Another guild's stuck recording is invisible unless its id is passed in.
        val elsewhere = recording(other.id, channelOther.id, RecordingStatus.PROCESSING, cutoff.minusSeconds(1800))

        val wanted = setOf(guildA.id, guildB.id)
        assertEquals(listOf(oldest, newer), persistence.sessions.listStuck(wanted, cutoff, 10).map { it.id })
        assertEquals(listOf(oldest), persistence.sessions.listStuck(wanted, cutoff, 1).map { it.id })
        assertEquals(
            listOf(elsewhere),
            persistence.sessions.listStuck(setOf(other.id), cutoff, 10).map { it.id },
        )
        assertEquals(emptyList<RecordingSession>(), persistence.sessions.listStuck(emptySet(), cutoff, 10))
    }

    @Test
    fun `orphanedSessions picks live sessions with no live lease and counts them`() {
        val liveStatuses = setOf(RecordingStatus.RECORDING, RecordingStatus.RECONNECTING, RecordingStatus.CONNECTING)
        val now = databaseNow()
        // Other tests leave live rows behind, so assert on relative growth, not absolute totals.
        val orphanedBefore = persistence.sessions.countOrphanedSessions(liveStatuses, now)
        val completedBefore = persistence.sessions.countOrphanedSessions(setOf(RecordingStatus.COMPLETED), now)
        val guild = persistence.guilds.upsert(306u, "Guild")
        var nextChannel = 1306uL
        fun live(status: RecordingStatus): Pair<UUID, UUID> {
            val channel = persistence.channels.upsert(guild.id, nextChannel++, "Channel")
            val id = persistence.sessions.create(guild.id, channel.id).id
            assertTrue(persistence.sessions.transition(id, RecordingStatus.IDLE, status))
            return id to channel.id
        }
        fun expireLease(sessionId: UUID) {
            execute(
                "UPDATE recording_leases SET lease_until = UTC_TIMESTAMP(3) - INTERVAL 1 HOUR " +
                    "WHERE session_id = UNHEX(REPLACE('$sessionId', '-', ''))",
            )
        }

        val (held, heldChannel) = live(RecordingStatus.RECORDING)
        assertTrue(persistence.leases.acquire(guild.id, heldChannel, held, "owner", lease))
        val (expired, expiredChannel) = live(RecordingStatus.RECONNECTING)
        assertTrue(persistence.leases.acquire(guild.id, expiredChannel, expired, "owner", lease))
        expireLease(expired)
        val (noLease, _) = live(RecordingStatus.CONNECTING)
        // A completed session keeps its stale lease row in production: status still excludes it.
        val (completed, completedChannel) = live(RecordingStatus.COMPLETED)
        assertTrue(persistence.leases.acquire(guild.id, completedChannel, completed, "owner", lease))
        expireLease(completed)

        assertEquals(
            setOf(expired, noLease),
            persistence.sessions.orphanedSessions(listOf(held, expired, noLease, completed), now),
        )
        assertEquals(emptySet<UUID>(), persistence.sessions.orphanedSessions(emptyList(), now))
        assertEquals(orphanedBefore + 2, persistence.sessions.countOrphanedSessions(liveStatuses, now))
        // The COMPLETED fixture documents that status filtering is the caller's job:
        // the metric only ever passes live statuses.
        assertEquals(
            completedBefore + 1,
            persistence.sessions.countOrphanedSessions(setOf(RecordingStatus.COMPLETED), now),
        )
        assertEquals(0L, persistence.sessions.countOrphanedSessions(emptySet(), now))
    }

    @Test
    fun `counts running jobs that exceed the staleness threshold`() {
        val session = session(246u)
        val job = queue.enqueue(
            JobTypes.GENERATE_SUMMARY, JsonPrimitive(session.id.toString()),
            "GENERATE_SUMMARY:${session.id}:stale", sessionId = session.id,
        )
        val claimed = queue.claim("owner", lease).single { it.id == job.id }

        // しきい値より新しい RUNNING は数えない。
        assertEquals(0L, queue.countStaleRunning(java.time.Duration.ofMinutes(60)))

        // claim 時刻を 2 時間前に巻き戻すと、RUNNING のまま停滞していると判定される。
        execute("UPDATE processing_jobs SET started_at = UTC_TIMESTAMP(3) - INTERVAL 2 HOUR WHERE id = ${
            "UNHEX(REPLACE('${job.id}', '-', ''))"
        }")
        assertEquals(1L, queue.countStaleRunning(java.time.Duration.ofMinutes(60)))

        assertTrue(queue.complete(claimed))
        assertEquals(0L, queue.countStaleRunning(java.time.Duration.ofMinutes(60)))
        deleteTranscripts(session.id)
    }

    @Test
    fun `live segment is skipped once the session is completed`() {
        val sessionId = session(244u).id
        assertTrue(persistence.sessions.transition(sessionId, RecordingStatus.IDLE, RecordingStatus.COMPLETED))
        persistence.saveLiveSegment(
            sessionId, 1uL, 0, 60_000, "ja", "model",
            listOf(TranscriptSegment(0, 1_000, "あ", 1uL)), summaryLiveEnabled = true, segmentSeqNo = 1,
        )
        assertNull(persistence.transcripts.findBySession(sessionId))
        assertFalse(queue.hasOutstanding(sessionId, JobTypes.GENERATE_SUMMARY))
        deleteTranscripts(sessionId)
    }

    private fun session(discordId: ULong): RecordingSession {
        val guild = persistence.guilds.upsert(discordId, "Guild")
        val channel = persistence.channels.upsert(guild.id, discordId + 1000u, "Channel")
        return persistence.sessions.create(guild.id, channel.id)
    }

    private fun deleteTranscripts(sessionId: UUID) {
        val hex = "UNHEX(REPLACE('$sessionId', '-', ''))"
        execute("DELETE FROM transcript_segments WHERE transcript_id IN (SELECT id FROM transcripts WHERE session_id = $hex)")
        execute("DELETE FROM transcript_tracks WHERE transcript_id IN (SELECT id FROM transcripts WHERE session_id = $hex)")
        execute("DELETE FROM transcripts WHERE session_id = $hex")
        execute("DELETE FROM processing_jobs WHERE session_id = $hex")
    }

    private fun enqueue(key: String, runAt: Instant? = null, maxAttempts: Int = 5) =
        queue.enqueue(JobTypes.FINALIZE_RECORDING, JsonPrimitive("test"), key, runAt, maxAttempts)

    private fun expireLeases() {
        execute("UPDATE processing_jobs SET lease_until = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE status = 'RUNNING'")
    }

    private fun tables(): Map<String, Pair<String, String>> = query(
        "SELECT TABLE_NAME, ENGINE, TABLE_COLLATION FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE()",
    ) { rows ->
        buildMap {
            while (rows.next()) put(rows.getString(1), rows.getString(2) to rows.getString(3))
        }
    }

    private fun databaseNow(): Instant = query("SELECT UTC_TIMESTAMP(3)") {
        check(it.next())
        it.getObject(1, LocalDateTime::class.java).toUtcInstant()
    }

    @Test
    fun `consent grant revoke and upsert are per guild and user`() {
        val guild = persistence.guilds.upsert(9_001u, "Consent A")
        val other = persistence.guilds.upsert(9_002u, "Consent B")
        val consents = persistence.consents
        assertFalse(consents.isGranted(guild.id, 1u))
        assertTrue(consents.listGranted(guild.id).isEmpty())

        consents.grant(guild.id, 1u)
        consents.grant(guild.id, ULong.MAX_VALUE)
        consents.grant(guild.id, 1u)
        consents.upsert(other.id, 2u, true)
        assertTrue(consents.isGranted(guild.id, 1u))
        assertFalse(consents.isGranted(other.id, 1u))
        assertEquals(setOf(1uL, ULong.MAX_VALUE), consents.listGranted(guild.id))

        consents.revoke(guild.id, 1u)
        assertFalse(consents.isGranted(guild.id, 1u))
        assertEquals(setOf(ULong.MAX_VALUE), consents.listGranted(guild.id))
        assertEquals(listOf(1uL to false, ULong.MAX_VALUE to true), consents.list(guild.id).map { it.userId to it.granted })
        assertEquals(setOf(2uL), consents.listGranted(other.id))

        consents.upsert(guild.id, 1u, true)
        assertTrue(consents.isGranted(guild.id, 1u))
        assertEquals(2, consents.list(guild.id).size)
    }

    @Test
    fun `consent requires an existing guild`() {
        assertThrows(Exception::class.java) { persistence.consents.grant(UUID.randomUUID(), 1u) }
    }

    @Test
    fun `audit log records entries and lists them per recording newest first`() {
        val session = session(231u)
        val other = session(232u)
        val audit = persistence.auditLogs
        fun details(id: UUID, tag: String) = kotlinx.serialization.json.buildJsonObject {
            put("recordingId", id.toString())
            put("tag", tag)
        }
        audit.record(session.guildId, 42u, "export.download", details(session.id, "first"))
        Thread.sleep(5)
        audit.record(session.guildId, null, "access.denied", details(session.id, "second"))
        audit.record(other.guildId, ULong.MAX_VALUE, "export.download", details(other.id, "other"))
        audit.record(null, 1u, "auth.login", kotlinx.serialization.json.buildJsonObject { put("guildCount", 2) })

        val logs = audit.listBySession(session.id)
        assertEquals(listOf("second", "first"), logs.map { (it.details["tag"] as JsonPrimitive).content })
        assertEquals(listOf("access.denied", "export.download"), logs.map { it.action })
        assertEquals(listOf(null, 42uL), logs.map { it.actorUserId })
        assertTrue(logs.all { it.guildId == session.guildId })
        assertEquals(listOf("first"), audit.listBySession(session.id, limit = 1, offset = 1).map { (it.details["tag"] as JsonPrimitive).content })
        assertEquals(ULong.MAX_VALUE, audit.listBySession(other.id).single().actorUserId)
        assertEquals(1L, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'auth.login' AND guild_id IS NULL"))
    }

    @Test
    fun `audit log rejects oversized details and invalid actions`() {
        val audit = persistence.auditLogs
        val big = kotlinx.serialization.json.buildJsonObject { put("x", "a".repeat(AuditLogRepository.MAX_DETAILS_CHARS)) }
        assertThrows(IllegalArgumentException::class.java) { audit.record(null, null, "auth.login", big) }
        assertThrows(IllegalArgumentException::class.java) { audit.record(null, null, "", JsonObject(emptyMap())) }
        assertThrows(IllegalArgumentException::class.java) { audit.record(null, null, "a".repeat(65), JsonObject(emptyMap())) }
    }

    private fun count(sql: String): Long = query(sql) {
        check(it.next())
        it.getLong(1)
    }

    private fun <T> query(sql: String, read: (ResultSet) -> T): T = connection().use { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(sql).use(read) }
    }

    private fun execute(sql: String) {
        connection().use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun connection(): Connection =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password)

    private fun dockerCliAvailable(): Boolean {
        val process = try {
            ProcessBuilder("docker", "info").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        } catch (_: java.io.IOException) {
            return false
        }
        if (process.waitFor(5, SECONDS)) return process.exitValue() == 0
        process.destroyForcibly()
        return false
    }
}
