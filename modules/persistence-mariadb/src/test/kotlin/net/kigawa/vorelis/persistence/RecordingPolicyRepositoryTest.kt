package net.kigawa.vorelis.persistence

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.DockerClientFactory
import org.testcontainers.mariadb.MariaDBContainer
import java.sql.DriverManager
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RecordingPolicyRepositoryTest {
    private val container = MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString())
    private lateinit var persistence: MariaDbPersistence
    private val policies get() = persistence.recordingPolicies

    @BeforeAll
    fun startMariaDb() {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable, "Docker unavailable")
        container.start()
        persistence = MariaDbPersistence.open(
            DatabaseConfig(container.host, container.getMappedPort(3306), container.databaseName, container.username, container.password),
        )
    }

    @AfterAll
    fun stopMariaDb() {
        if (::persistence.isInitialized) persistence.close()
        container.stop()
    }

    private fun ids(vararg v: Long) = JsonArray(v.map { JsonPrimitive(it.toString()) })

    @Test
    fun `a guild without a row is disabled with defaults`() {
        val guild = persistence.guilds.upsert(100u, "G")
        val effective = policies.findEffective(guild.id).settings
        assertEquals(RecordingPolicySettings(), effective)
        assertFalse(effective.enabled)
    }

    @Test
    fun `upsert replaces the guild default and drops unknown keys`() {
        val guild = persistence.guilds.upsert(101u, "G")
        policies.upsert(guild.id, null, buildJsonObject { put("enabled", true); put("minimumMembers", 2); put("bogus", "x") })
        policies.upsert(
            guild.id, null,
            buildJsonObject {
                put("enabled", true); put("minimumMembers", 3); put("startDelaySeconds", 5); put("stopDelaySeconds", 7)
                put("targetChannels", ids(11, 12)); put("excludedUsers", ids(9)); put("maximumDurationSeconds", 3600)
            },
        )
        val s = policies.findEffective(guild.id).settings
        assertEquals(
            RecordingPolicySettings(true, setOf(11uL, 12uL), 3, 5, 7, emptySet(), setOf(9uL), 3600),
            s,
        )
        val rows = DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
            c.createStatement().use { st -> st.executeQuery("SELECT COUNT(*), MAX(settings LIKE '%bogus%') FROM recording_policies WHERE guild_id = UNHEX('${guild.id.toString().replace("-", "")}')").use { it.next(); it.getInt(1) to it.getInt(2) } }
        }
        assertEquals(1 to 0, rows)
    }

    @Test
    fun `a channel row overrides only the keys it sets and other channels keep the default`() {
        val guild = persistence.guilds.upsert(102u, "G")
        val a = persistence.channels.upsert(guild.id, 21u, "a")
        val b = persistence.channels.upsert(guild.id, 22u, "b")
        policies.upsert(guild.id, null, buildJsonObject { put("enabled", true); put("minimumMembers", 2); put("stopDelaySeconds", 60) })
        policies.upsert(guild.id, a.id, buildJsonObject { put("minimumMembers", 1); put("maximumDurationSeconds", JsonNull) })

        val effectiveA = policies.findEffective(guild.id, a.id).settings
        assertTrue(effectiveA.enabled)
        assertEquals(1, effectiveA.minimumMembers)
        assertEquals(60, effectiveA.stopDelaySeconds)
        assertEquals(2, policies.findEffective(guild.id, b.id).settings.minimumMembers)
        assertEquals(2, policies.findEffective(guild.id).settings.minimumMembers)

        val all = policies.resolveAll(guild.id)
        assertEquals(2, all.default.minimumMembers)
        assertEquals(1, all.forChannel(21u).minimumMembers)
        assertEquals(2, all.forChannel(22u).minimumMembers)
        assertEquals(setOf(21uL), all.byChannel.keys)
    }

    @Test
    fun `update merges into the stored object`() {
        val guild = persistence.guilds.upsert(103u, "G")
        policies.update(guild.id, null, buildJsonObject { put("minimumMembers", 4) })
        policies.update(guild.id, null, buildJsonObject { put("enabled", true) })
        val s = policies.findEffective(guild.id).settings
        assertTrue(s.enabled)
        assertEquals(4, s.minimumMembers)
    }

    @Test
    fun `invalid values are rejected and nothing is stored`() {
        val guild = persistence.guilds.upsert(104u, "G")
        val bad = listOf(
            buildJsonObject { put("enabled", "yes") },
            buildJsonObject { put("minimumMembers", 0) },
            buildJsonObject { put("startDelaySeconds", -1) },
            buildJsonObject { put("stopDelaySeconds", 1.5) },
            buildJsonObject { put("maximumDurationSeconds", 0) },
            buildJsonObject { put("targetChannels", "123") },
            buildJsonObject { put("excludedUsers", JsonArray(listOf(JsonPrimitive("abc")))) },
        )
        for (settings in bad) assertThrows(IllegalArgumentException::class.java, { policies.upsert(guild.id, null, settings) }, settings.toString())
        assertEquals(RecordingPolicySettings(), policies.findEffective(guild.id).settings)
    }

    @Test
    fun `fromJson fills defaults and treats a null maximum duration as unlimited`() {
        val s = RecordingPolicySettings.fromJson(buildJsonObject { put("maximumDurationSeconds", JsonNull); put("unknown", 1) })
        assertNull(s.maximumDurationSeconds)
        assertEquals(RecordingPolicySettings(), s)
    }
}
