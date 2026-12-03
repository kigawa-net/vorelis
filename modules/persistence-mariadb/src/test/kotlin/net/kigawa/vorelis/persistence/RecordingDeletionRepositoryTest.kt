package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordingDeletionRepositoryTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private val start = Instant.parse("2026-01-02T03:04:05.000Z")

    @BeforeAll
    fun startMariaDb() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(
                container.host, container.getMappedPort(3306), container.databaseName, container.username, container.password,
            ),
        )
    }

    @AfterAll
    fun stopMariaDb() {
        if (::persistence.isInitialized) persistence.close()
        container.stop()
    }

    @Test
    fun `deleteSession removes every dependent row and leaves other recordings alone`() {
        val target = fixture(1u)
        val other = fixture(2u)

        val deleted = checkNotNull(persistence.recordingDeletions.deleteSession(target))
        assertEquals(1, deleted.segments)
        assertEquals(1, deleted.exports)
        for (table in DEPENDENT_TABLES) {
            assertEquals(0L, rowsFor(table, target), "$table still has rows for the deleted session")
            assertEquals(1L, rowsFor(table, other), "$table lost rows of an unrelated session")
        }
        assertNull(persistence.sessions.find(target))
        assertNotNull(persistence.sessions.find(other))
    }

    @Test
    fun `findTargets returns guild and object keys before deletion and deletion is idempotent`() {
        val session = fixture(3u)
        val targets = checkNotNull(persistence.recordingDeletions.findTargets(session))
        assertEquals(listOf(segmentKey(3u, session)), targets.segmentObjectKeys)
        assertEquals(listOf(exportKey(3u, session)), targets.exportObjectKeys)
        assertEquals(checkNotNull(persistence.sessions.find(session)).guildId, targets.guildId)

        assertNotNull(persistence.recordingDeletions.deleteSession(session))
        assertNull(persistence.recordingDeletions.deleteSession(session))
        assertNull(persistence.recordingDeletions.findTargets(session))
    }

    @Test
    fun `findExpired selects completed sessions that ended before the cutoff, oldest first`() {
        val cutoff = start.plus(Duration.ofDays(10))
        val older = completed(4u, endedAt = start)
        val newer = completed(5u, endedAt = start.plus(Duration.ofDays(1)))
        val tooRecent = completed(6u, endedAt = cutoff.plusMillis(1))
        val notEnded = completed(7u, endedAt = null)
        val stillRecording = persistence.sessions.create(channelOf(8u).guildId, channelOf(8u).id).id
        persistence.sessions.setStartedAt(stillRecording, start)
        persistence.sessions.setEndedAt(stillRecording, start)
        val ours = setOf(older, newer, tooRecent, notEnded, stillRecording)

        val all = persistence.recordingDeletions.findExpired(cutoff, 10_000)
        val mine = all.map { it.sessionId }.filter { it in ours }
        assertEquals(listOf(older, newer), mine)
        assertFalse(all.any { it.sessionId == tooRecent || it.sessionId == notEnded || it.sessionId == stillRecording })
        assertEquals(all.take(1), persistence.recordingDeletions.findExpired(cutoff, 1))
        assertFalse(persistence.recordingDeletions.findExpired(start.minusSeconds(1), 10_000).any { it.sessionId == older })
    }

    @Test
    fun `reviveFailed puts a permanently failed job back in the queue`() {
        val session = fixture(9u)
        val key = JobTypes.deleteRecordingKey(session)
        val first = persistence.jobs.enqueue(JobTypes.DELETE_RECORDING, JsonPrimitive("x"), key, sessionId = session)
        val claimed = persistence.jobs.claim("owner-revive", Duration.ofMinutes(1), 10).single { it.id == first.id }
        assertTrue(persistence.jobs.failPermanently(claimed, "boom"))

        // Without the option a duplicate key keeps the failed job as it is.
        assertEquals(JobStatus.FAILED, persistence.jobs.enqueue(JobTypes.DELETE_RECORDING, JsonPrimitive("x"), key).status)
        val revived = persistence.jobs.enqueue(JobTypes.DELETE_RECORDING, JsonPrimitive("x"), key, reviveFailed = true)
        assertEquals(first.id, revived.id)
        assertEquals(JobStatus.PENDING, revived.status)
        assertEquals(0, revived.attempts)
        assertNull(revived.lastError)
    }

    /** Creates a session with rows in every table that depends on it, and a stored segment and export. */
    private fun fixture(discordId: ULong): UUID {
        val channel = channelOf(discordId)
        val session = persistence.sessions.create(channel.guildId, channel.id).id
        persistence.sessions.setStartedAt(session, start)
        persistence.sessions.setEndedAt(session, start.plusSeconds(60))
        persistence.sessions.transition(session, RecordingStatus.IDLE, RecordingStatus.COMPLETED)
        persistence.participants.join(session, discordId, start)
        val track = persistence.tracks.upsert(session, discordId, 7u)
        persistence.segments.register(
            SegmentMetadata(session, track.id, 1, segmentKey(discordId, session), 1, 4, 0, 20),
        )
        persistence.gaps.record(session, track.id, 0, 10)
        persistence.exports.register(session, "ogg", exportKey(discordId, session), 4)
        val transcript = persistence.transcripts.save(session, "ja", "model", "text", 1.0, listOf(TranscriptSegment(0, 10, "hello")))
        persistence.summaries.upsert(transcript, "# summary", "model")
        persistence.chatMessages.save(session, discordId, discordId, "投稿者", 1000, "こんにちは")
        execute(
            "INSERT INTO recording_consents (id, session_id, user_id, granted) VALUES " +
                "(${bin(UUID.randomUUID())}, ${bin(session)}, $discordId, TRUE)",
        )
        execute(
            "INSERT INTO recording_leases (id, guild_id, channel_id, session_id, owner, lease_until) VALUES " +
                "(${bin(UUID.randomUUID())}, ${bin(channel.guildId)}, ${bin(channel.id)}, ${bin(session)}, 'w', UTC_TIMESTAMP(3) + INTERVAL 1 HOUR)",
        )
        return session
    }

    private fun completed(discordId: ULong, endedAt: Instant?): UUID {
        val channel = channelOf(discordId)
        val session = persistence.sessions.create(channel.guildId, channel.id).id
        persistence.sessions.transition(session, RecordingStatus.IDLE, RecordingStatus.COMPLETED)
        persistence.sessions.setStartedAt(session, start)
        if (endedAt != null) persistence.sessions.setEndedAt(session, endedAt)
        return session
    }

    private fun channelOf(discordId: ULong): Channel {
        val guild = persistence.guilds.upsert(discordId, "Guild $discordId")
        return persistence.channels.upsert(guild.id, discordId + 1000u, "Channel $discordId")
    }

    // Opaque strings here: the repository stores object keys without interpreting them.
    private fun segmentKey(discordId: ULong, session: UUID) = "segments/$discordId/$session.opuspack"

    private fun exportKey(discordId: ULong, session: UUID) = "exports/$discordId/$session/mix.ogg"

    private fun rowsFor(table: String, session: UUID): Long = when (table) {
        "recording_sessions" -> count("SELECT COUNT(*) FROM recording_sessions WHERE id = ${bin(session)}")
        "transcript_segments" -> count(
            "SELECT COUNT(*) FROM transcript_segments x JOIN transcripts t ON t.id = x.transcript_id " +
                "WHERE t.session_id = ${bin(session)}",
        )
        "summaries" -> count(
            "SELECT COUNT(*) FROM summaries x JOIN transcripts t ON t.id = x.transcript_id WHERE t.session_id = ${bin(session)}",
        )
        else -> count("SELECT COUNT(*) FROM $table WHERE session_id = ${bin(session)}")
    }

    private fun bin(id: UUID) = "UNHEX(REPLACE('$id', '-', ''))"

    private fun count(sql: String): Long = connection().use { c ->
        c.createStatement().use { s -> s.executeQuery(sql).use { rs -> rs.next(); rs.getLong(1) } }
    }

    private fun execute(sql: String) {
        connection().use { c -> c.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun connection(): Connection = DriverManager.getConnection(container.jdbcUrl, container.username, container.password)

    private companion object {
        val DEPENDENT_TABLES = listOf(
            "transcript_segments", "summaries", "transcripts", "chat_messages", "recording_exports", "recording_segments",
            "recording_gaps", "recording_tracks", "recording_consents", "recording_participants",
            "recording_leases", "recording_sessions",
        )
    }
}
