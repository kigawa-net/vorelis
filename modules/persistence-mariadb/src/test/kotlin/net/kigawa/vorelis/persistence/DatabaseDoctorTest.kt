package net.kigawa.vorelis.persistence

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.SQLException
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseDoctorTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var config: DatabaseConfig

    @BeforeAll
    fun start() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
        config = DatabaseConfig(container.host, container.getMappedPort(3306), container.databaseName, container.username, container.password)
    }

    @AfterAll
    fun stop() = container.stop()

    @Test
    fun `an unmigrated database reports pending migrations and is not modified, then reads work after migrating`() {
        DatabaseDoctor(config).use { doctor ->
            val before = doctor.migrations()
            assertFalse(before.upToDate)
            assertEquals(0, before.applied)
            assertTrue(before.pending.isNotEmpty())
            assertThrows(SQLException::class.java) { doctor.canRead("processing_jobs") }
            // Inspecting must not have applied anything.
            assertEquals(before, doctor.migrations())

            MariaDbPersistence.open(config).close()

            val after = doctor.migrations()
            assertTrue(after.upToDate)
            assertEquals(before.pending.size, after.applied)
            doctor.canRead("processing_jobs")
            doctor.canRead("audit_logs")
        }
    }

    @Test
    fun `only whitelisted tables can be probed`() {
        DatabaseDoctor(config).use {
            assertThrows(IllegalArgumentException::class.java) { it.canRead("processing_jobs; DROP TABLE processing_jobs") }
        }
    }
}
