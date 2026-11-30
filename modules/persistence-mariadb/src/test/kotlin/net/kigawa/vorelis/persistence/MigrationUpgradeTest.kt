package net.kigawa.vorelis.persistence

import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID

/** Upgrades a database that already holds data from an old schema version to the latest one. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationUpgradeTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
    }

    @AfterAll
    fun stop() {
        container.stop()
    }

    /** Fresh database per test. */
    private fun freshDb(): String {
        val name = "mig_" + UUID.randomUUID().toString().replace("-", "")
        // The container's root password equals the configured password; the app user cannot create databases.
        DriverManager.getConnection(container.jdbcUrl, "root", container.password).use { c ->
            c.exec("CREATE DATABASE $name")
            c.exec("GRANT ALL ON $name.* TO '${container.username}'@'%'")
        }
        return name
    }

    private fun flywayFor(db: String) =
        Flyway.configure().dataSource(container.jdbcUrl.replace("/${container.databaseName}", "/$db"), container.username, container.password)

    private fun connectTo(db: String): Connection =
        DriverManager.getConnection(container.jdbcUrl.replace("/${container.databaseName}", "/$db"), container.username, container.password)

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.count(table: String): Int =
        createStatement().use { s -> s.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) } }

    private fun Connection.query(sql: String): List<List<Any?>> = createStatement().use { s ->
        s.executeQuery(sql).use { rs ->
            val n = rs.metaData.columnCount
            buildList { while (rs.next()) add((1..n).map { rs.getObject(it) }) }
        }
    }

    private fun validateLatest(db: String) {
        val f = flywayFor(db).load()
        f.migrate()
        f.validate()
        assertEquals(0, f.info().pending().size)
    }

    /** Guild/channel/session fixture with hex ids: guild g, channel c, sessions s1 (RECORDING) and s2 (COMPLETED). */
    private fun Connection.seedBase() {
        exec("INSERT INTO guilds (id, discord_id, name) VALUES (UNHEX('01000000000000000000000000000001'), 1, 'g')")
        exec("INSERT INTO channels (id, guild_id, discord_id, name) VALUES (UNHEX('02000000000000000000000000000001'), UNHEX('01000000000000000000000000000001'), 10, 'vc1')")
        exec("INSERT INTO channels (id, guild_id, discord_id, name) VALUES (UNHEX('02000000000000000000000000000002'), UNHEX('01000000000000000000000000000001'), 11, 'vc2')")
        exec(
            "INSERT INTO recording_sessions (id, guild_id, channel_id, status, started_at) VALUES " +
                "(UNHEX('03000000000000000000000000000001'), UNHEX('01000000000000000000000000000001'), UNHEX('02000000000000000000000000000001'), 'RECORDING', UTC_TIMESTAMP(3))",
        )
        exec(
            "INSERT INTO recording_sessions (id, guild_id, channel_id, status, started_at, ended_at) VALUES " +
                "(UNHEX('03000000000000000000000000000002'), UNHEX('01000000000000000000000000000001'), UNHEX('02000000000000000000000000000002'), 'COMPLETED', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))",
        )
        exec("INSERT INTO recording_tracks (id, session_id, user_id, ssrc) VALUES (UNHEX('04000000000000000000000000000001'), UNHEX('03000000000000000000000000000001'), 100, 1)")
        exec("INSERT INTO recording_tracks (id, session_id, user_id, ssrc) VALUES (UNHEX('04000000000000000000000000000002'), UNHEX('03000000000000000000000000000002'), 100, 2)")
    }

    @Test
    fun `V9 to latest fills lease channel_id from the session and keeps all data`() {
        val db = freshDb()
        flywayFor(db).target("9").load().migrate()
        connectTo(db).use { c ->
            c.seedBase()
            c.exec(
                "INSERT INTO recording_leases (id, guild_id, session_id, owner, lease_until) VALUES " +
                    "(UNHEX('05000000000000000000000000000001'), UNHEX('01000000000000000000000000000001'), UNHEX('03000000000000000000000000000001'), 'bot-a', UTC_TIMESTAMP(3))",
            )
            c.exec("INSERT INTO recording_gaps (id, session_id, track_id, start_millis, end_millis) VALUES (UNHEX('06000000000000000000000000000001'), UNHEX('03000000000000000000000000000001'), UNHEX('04000000000000000000000000000001'), 0, 10)")
        }
        validateLatest(db)
        connectTo(db).use { c ->
            assertEquals(1, c.count("recording_leases"))
            assertEquals(
                listOf(listOf("02000000000000000000000000000001")),
                c.query("SELECT HEX(channel_id) FROM recording_leases").map { listOf(it[0].toString().lowercase()) },
            )
            assertEquals(1, c.count("guilds"))
            assertEquals(2, c.count("channels"))
            assertEquals(2, c.count("recording_sessions"))
            assertEquals(2, c.count("recording_tracks"))
            assertEquals(1, c.count("recording_gaps"))
            // one lease per channel
            assertThrows(SQLException::class.java) {
                c.exec(
                    "INSERT INTO recording_leases (id, guild_id, channel_id, session_id, owner, lease_until) VALUES " +
                        "(UNHEX('05000000000000000000000000000002'), UNHEX('01000000000000000000000000000001'), UNHEX('02000000000000000000000000000001'), UNHEX('03000000000000000000000000000001'), 'bot-b', UTC_TIMESTAMP(3))",
                )
            }
            // a second channel of the same guild may now hold its own lease
            c.exec(
                "INSERT INTO recording_leases (id, guild_id, channel_id, session_id, owner, lease_until) VALUES " +
                    "(UNHEX('05000000000000000000000000000003'), UNHEX('01000000000000000000000000000001'), UNHEX('02000000000000000000000000000002'), UNHEX('03000000000000000000000000000002'), 'bot-b', UTC_TIMESTAMP(3))",
            )
            assertEquals(2, c.count("recording_leases"))
        }
    }

    @Test
    fun `V5 deduplicates summaries keeping the newest`() {
        val db = freshDb()
        flywayFor(db).target("4").load().migrate()
        connectTo(db).use { c ->
            c.seedBase()
            c.exec("INSERT INTO transcripts (id, session_id) VALUES (UNHEX('07000000000000000000000000000001'), UNHEX('03000000000000000000000000000002'))")
            c.exec("INSERT INTO summaries (id, transcript_id, text, created_at) VALUES (UNHEX('08000000000000000000000000000001'), UNHEX('07000000000000000000000000000001'), 'old', '2026-01-01 00:00:00.000')")
            c.exec("INSERT INTO summaries (id, transcript_id, text, created_at) VALUES (UNHEX('08000000000000000000000000000002'), UNHEX('07000000000000000000000000000001'), 'new', '2026-02-01 00:00:00.000')")
        }
        validateLatest(db)
        connectTo(db).use { c ->
            assertEquals(listOf(listOf<Any?>("new")), c.query("SELECT text FROM summaries"))
            assertEquals(1, c.count("transcripts"))
            assertEquals(2, c.count("recording_sessions"))
            assertThrows(SQLException::class.java) {
                c.exec("INSERT INTO summaries (id, transcript_id, text) VALUES (UNHEX('08000000000000000000000000000003'), UNHEX('07000000000000000000000000000001'), 'dup')")
            }
        }
    }

    @Test
    fun `V8 makes gap track_id nullable and keeps existing gaps`() {
        val db = freshDb()
        flywayFor(db).target("7").load().migrate()
        connectTo(db).use { c ->
            c.seedBase()
            c.exec("INSERT INTO recording_gaps (id, session_id, track_id, start_millis, end_millis) VALUES (UNHEX('06000000000000000000000000000001'), UNHEX('03000000000000000000000000000001'), UNHEX('04000000000000000000000000000001'), 0, 10)")
            assertThrows(SQLException::class.java) {
                c.exec("INSERT INTO recording_gaps (id, session_id, track_id, start_millis, end_millis) VALUES (UNHEX('06000000000000000000000000000002'), UNHEX('03000000000000000000000000000001'), NULL, 0, 10)")
            }
        }
        validateLatest(db)
        connectTo(db).use { c ->
            assertEquals(1, c.count("recording_gaps"))
            assertEquals(listOf(listOf<Any?>("unknown")), c.query("SELECT reason FROM recording_gaps"))
            c.exec("INSERT INTO recording_gaps (id, session_id, track_id, start_millis, end_millis, reason) VALUES (UNHEX('06000000000000000000000000000002'), UNHEX('03000000000000000000000000000001'), NULL, 0, 10, 'voice_lost')")
            assertEquals(2, c.count("recording_gaps"))
        }
    }
}
