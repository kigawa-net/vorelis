package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SearchRepositoryTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private lateinit var guildA: Guild
    private lateinit var guildB: Guild
    private lateinit var oldSession: UUID
    private lateinit var newSession: UUID
    private lateinit var otherSession: UUID

    @BeforeAll
    fun setUp() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(container.host, container.getMappedPort(3306), container.databaseName, container.username, container.password),
        )
        guildA = persistence.guilds.upsert(1u, "A")
        guildB = persistence.guilds.upsert(2u, "B")
        oldSession = session(guildA, 10u, "2026-01-01T00:00:00Z", listOf(
            TranscriptSegment(5000, 6000, "明日の会議について"), TranscriptSegment(1000, 2000, "100% done"),
        ))
        newSession = session(guildA, 11u, "2026-02-01T00:00:00Z", listOf(
            TranscriptSegment(3000, 4000, "会議を始めます"), TranscriptSegment(0, 1000, "a_b and a!b"), TranscriptSegment(9000, 9500, "Hello World"),
        ))
        otherSession = session(guildB, 20u, "2026-03-01T00:00:00Z", listOf(TranscriptSegment(0, 1000, "秘密の会議")))
        execute("UPDATE transcript_segments SET user_id = 42 WHERE text = 'Hello World'")
    }

    @AfterAll
    fun tearDown() {
        if (::persistence.isInitialized) persistence.close()
        container.stop()
    }

    private val both get() = setOf(guildA.id, guildB.id)

    @Test
    fun `results are limited to the given guilds`() {
        assertEquals(setOf(oldSession, newSession), persistence.search.search(setOf(guildA.id), "会議", 50, 0).hits.map { it.recordingId }.toSet())
        assertEquals(listOf(otherSession), persistence.search.search(setOf(guildB.id), "会議", 50, 0).hits.map { it.recordingId })
        assertEquals(3, persistence.search.search(both, "会議", 50, 0).hits.size)
        assertTrue(persistence.search.search(emptySet(), "会議", 50, 0).hits.isEmpty())
        assertTrue(persistence.search.search(setOf(UUID.randomUUID()), "会議", 50, 0).hits.isEmpty())
    }

    @Test
    fun `hits carry every field and are ordered newest session first then by time`() {
        val hits = persistence.search.search(setOf(guildA.id), "会議", 50, 0).hits
        assertEquals(listOf(newSession, oldSession), hits.map { it.recordingId })
        assertEquals(listOf("会議を始めます", "明日の会議について"), hits.map { it.text })
        val hit = persistence.search.search(setOf(guildA.id), "hello", 50, 0).hits.single() // case-insensitive collation
        assertEquals(newSession, hit.recordingId)
        assertEquals(persistence.transcripts.findBySession(newSession)!!.id, hit.transcriptId)
        assertEquals(9000L, hit.startMillis)
        assertEquals(9500L, hit.endMillis)
        assertEquals(42uL, hit.userId)
        assertEquals(null, persistence.search.search(setOf(guildA.id), "始め", 5, 0).hits.single().userId)
    }

    @Test
    fun `wildcards and the escape character match literally`() {
        val s = persistence.search
        assertEquals(listOf("100% done"), s.search(both, "%", 50, 0).hits.map { it.text })
        assertEquals(listOf("a_b and a!b"), s.search(both, "a_b", 50, 0).hits.map { it.text })
        assertEquals(listOf("a_b and a!b"), s.search(both, "a!b", 50, 0).hits.map { it.text })
        assertTrue(s.search(both, "_", 50, 0).hits.all { "_" in it.text })
        assertEquals(1, s.search(both, "_", 50, 0).hits.size)
        assertTrue(s.search(both, "\\", 50, 0).hits.isEmpty())
        assertTrue(s.search(both, "' OR 1=1 --", 50, 0).hits.isEmpty())
        assertTrue(s.search(both, "会%議", 50, 0).hits.isEmpty())
    }

    @Test
    fun `paging walks through results without overlap`() {
        val all = persistence.search.search(both, "会議", 50, 0).hits.map { it.segmentId }
        assertEquals(3, all.size)
        val paged = (0 until 3).flatMap { persistence.search.search(both, "会議", 1, it).hits.map { h -> h.segmentId } }
        assertEquals(all, paged)
        assertTrue(persistence.search.search(both, "会議", 1, 3).hits.isEmpty())
    }

    @Test
    fun `query length and paging are validated`() {
        assertThrows(IllegalArgumentException::class.java) { persistence.search.search(both, "", 10, 0) }
        assertThrows(IllegalArgumentException::class.java) { persistence.search.search(both, "a".repeat(101), 10, 0) }
        assertThrows(IllegalArgumentException::class.java) { persistence.search.search(both, "a", 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { persistence.search.search(both, "a", 10, -1) }
        persistence.search.search(both, "a".repeat(100), 10, 0)
    }

    @Test
    fun `the result cap bounds offset plus limit`() {
        val capped = MariaDbSearchRepository(
            Database.connect(container.jdbcUrl, user = container.username, password = container.password), maxResults = 2,
        )
        assertEquals(2, capped.search(both, "会議", 50, 0).hits.size)
        assertEquals(1, capped.search(both, "会議", 50, 1).hits.size)
        assertTrue(capped.search(both, "会議", 50, 2).hits.isEmpty())
    }

    @Test
    fun `summaries are searchable per guild with excerpts`() {
        val newTranscript = persistence.transcripts.findBySession(newSession)!!.id
        val oldTranscript = persistence.transcripts.findBySession(oldSession)!!.id
        val otherTranscript = persistence.transcripts.findBySession(otherSession)!!.id
        persistence.summaries.upsert(newTranscript, "## 議事録\n決定事項: 会議の日程を確定する", "mock-llm")
        persistence.summaries.upsert(oldTranscript, "## 雑談\n何も決まっていない", "mock-llm")
        persistence.summaries.upsert(otherTranscript, "## 秘密\n会議の内容は秘密", "mock-llm")
        val hits = persistence.search.searchSummaries(setOf(guildA.id), "会議", 50, 0).hits
        assertEquals(listOf(newSession), hits.map { it.recordingId })
        val hit = hits.single()
        assertEquals(newTranscript, hit.transcriptId)
        assertEquals(persistence.summaries.findBySession(newSession)!!.id, hit.summaryId)
        assertEquals("mock-llm", hit.model)
        assertTrue("会議" in hit.excerpt)
        assertEquals(listOf(otherSession), persistence.search.searchSummaries(setOf(guildB.id), "会議", 50, 0).hits.map { it.recordingId })
        assertTrue(persistence.search.searchSummaries(emptySet(), "会議", 50, 0).hits.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { persistence.search.searchSummaries(both, "", 10, 0) }
    }

    private fun session(guild: Guild, discordId: ULong, startedAt: String, segments: List<TranscriptSegment>): UUID {
        val channel = persistence.channels.upsert(guild.id, discordId, "c$discordId")
        val id = persistence.sessions.create(guild.id, channel.id).id
        persistence.sessions.setStartedAt(id, Instant.parse(startedAt))
        persistence.transcripts.save(id, "ja", "m", segments.joinToString(" ") { it.text }, 1.0, segments)
        return id
    }

    private fun execute(sql: String) {
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
            c.createStatement().use { it.executeUpdate(sql) }
        }
    }
}
