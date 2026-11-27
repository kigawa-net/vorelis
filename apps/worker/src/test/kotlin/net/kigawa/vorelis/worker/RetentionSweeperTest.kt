package net.kigawa.vorelis.worker

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobStatus
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RetentionSweeperTest {
    private val mariaDb = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private val now = Instant.parse("2026-03-01T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)

    @BeforeAll
    fun startMariaDb() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        mariaDb.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password),
        )
    }

    @AfterAll
    fun stopMariaDb() {
        try {
            if (::persistence.isInitialized) persistence.close()
        } finally {
            mariaDb.stop()
        }
    }

    @Test
    fun `disabled retention queues nothing`() {
        val expired = completedSession(701u, endedAt = Instant.parse("2025-01-01T00:00:00Z"))
        val sweeper = RetentionSweeper(persistence.recordingDeletions, persistence.jobs, RetentionConfig(days = 0), clock)

        assertEquals(0, sweeper.sweepOnce())
        assertEquals(0, jobCount(expired))
    }

    @Test
    fun `only sessions older than the retention period are queued, each exactly once`() {
        val expired = completedSession(702u, endedAt = Instant.parse("2026-01-15T00:00:00Z"))
        val recent = completedSession(703u, endedAt = Instant.parse("2026-02-20T00:00:00Z"))
        val sweeper = RetentionSweeper(persistence.recordingDeletions, persistence.jobs, RetentionConfig(days = 30), clock)

        sweeper.sweepOnce()
        sweeper.sweepOnce()

        assertEquals(1, jobCount(expired))
        assertEquals(0, jobCount(recent))
        val job = persistence.jobs.enqueue(
            JobTypes.DELETE_RECORDING,
            kotlinx.serialization.json.JsonPrimitive("unused"),
            JobTypes.deleteRecordingKey(expired),
            sessionId = expired,
        )
        assertEquals(JobStatus.PENDING, job.status)
        val payload = job.payload.toString()
        assertTrue(payload.contains("\"source\":\"retention\""), payload)
        assertTrue(payload.contains(expired.toString()), payload)
    }

    @Test
    fun `a permanently failed deletion is revived by the next sweep`() {
        val expired = completedSession(704u, endedAt = Instant.parse("2026-01-10T00:00:00Z"))
        val sweeper = RetentionSweeper(persistence.recordingDeletions, persistence.jobs, RetentionConfig(days = 30), clock)
        sweeper.sweepOnce()
        val claimed = persistence.jobs.claim("sweep-test", Duration.ofMinutes(1), 100)
            .single { it.sessionId == expired }
        assertTrue(persistence.jobs.failPermanently(claimed, "boom"))

        sweeper.sweepOnce()

        assertEquals(JobStatus.PENDING, persistence.jobs.find(claimed.id)?.status)
    }

    @Test
    fun `run sweeps at startup and returns once shutdown is requested`() = runBlocking {
        val expired = completedSession(705u, endedAt = Instant.parse("2026-01-05T00:00:00Z"))
        val sweeper = RetentionSweeper(
            persistence.recordingDeletions, persistence.jobs, RetentionConfig(days = 30, sweepInterval = Duration.ofHours(1)), clock,
        )
        val running = launch(Dispatchers.Default) { sweeper.run() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (jobCount(expired) == 0L && System.nanoTime() < deadline) delay(50)
        sweeper.requestShutdown()
        running.join()
        assertEquals(1, jobCount(expired))
    }

    private fun completedSession(discordId: ULong, endedAt: Instant): UUID {
        val guild = persistence.guilds.upsert(discordId, "Guild $discordId")
        val channel = persistence.channels.upsert(guild.id, discordId + 1000u, "Channel")
        val session = persistence.sessions.create(guild.id, channel.id).id
        persistence.sessions.setStartedAt(session, endedAt.minusSeconds(60))
        persistence.sessions.setEndedAt(session, endedAt)
        persistence.sessions.transition(session, RecordingStatus.IDLE, RecordingStatus.COMPLETED)
        return session
    }

    private fun jobCount(session: UUID): Long =
        java.sql.DriverManager.getConnection(mariaDb.jdbcUrl, mariaDb.username, mariaDb.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery(
                    "SELECT COUNT(*) FROM processing_jobs WHERE type = 'DELETE_RECORDING' " +
                        "AND session_id = UNHEX(REPLACE('$session', '-', ''))",
                ).use { rs -> rs.next(); rs.getLong(1) }
            }
        }
}
