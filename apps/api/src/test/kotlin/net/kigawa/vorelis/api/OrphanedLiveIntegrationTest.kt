package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Duration
import java.util.UUID

class OrphanedLiveIntegrationTest {
    @Test
    fun `live and list responses flag sessions with no live channel lease`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(501u, "Guild")
                val channel = db.channels.upsert(guild.id, 601u, "voice")
                fun live(): UUID {
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                    return id
                }
                val held = live()
                db.leases.acquire(guild.id, channel.id, held, "owner", Duration.ofMinutes(1))
                // A fresh channel per session: the lease row is keyed by channel.
                val channel2 = db.channels.upsert(guild.id, 602u, "voice-2")
                val expired = db.sessions.create(guild.id, channel2.id).id
                db.sessions.transition(expired, RecordingStatus.IDLE, RecordingStatus.RECORDING)
                db.leases.acquire(guild.id, channel2.id, expired, "owner", Duration.ofMillis(1))
                Thread.sleep(50)
                val channel3 = db.channels.upsert(guild.id, 603u, "voice-3")
                val bare = db.sessions.create(guild.id, channel3.id).id
                db.sessions.transition(bare, RecordingStatus.IDLE, RecordingStatus.RECORDING)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ -> "x" }
                    }
                    val bearer = tokens.issue("42", setOf(guild.id.toString()))

                    val liveResponse = client.get("/api/v1/live") { bearerAuth(bearer) }
                    assertEquals(HttpStatusCode.OK, liveResponse.status)
                    val liveById = liveResponse.json<List<LiveSessionResponse>>().associateBy { it.id }
                    assertEquals(setOf(held.toString(), expired.toString(), bare.toString()), liveById.keys)
                    assertFalse(liveById.getValue(held.toString()).orphaned)
                    assertTrue(liveById.getValue(expired.toString()).orphaned)
                    assertTrue(liveById.getValue(bare.toString()).orphaned)

                    val listResponse =
                        client.get("/api/v1/recordings?guildId=${guild.id}&status=RECORDING") { bearerAuth(bearer) }
                    assertEquals(HttpStatusCode.OK, listResponse.status)
                    val listById = listResponse.json<List<RecordingSummary>>().associateBy { it.id }
                    assertEquals(setOf(held.toString(), expired.toString(), bare.toString()), listById.keys)
                    assertFalse(listById.getValue(held.toString()).orphaned)
                    assertTrue(listById.getValue(expired.toString()).orphaned)
                    assertTrue(listById.getValue(bare.toString()).orphaned)
                }
            }
        }
    }
}
