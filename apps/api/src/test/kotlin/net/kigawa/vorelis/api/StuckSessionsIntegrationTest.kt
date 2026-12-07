package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.JobTypes
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingStatus
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Instant
import java.util.UUID

class StuckSessionsIntegrationTest {
    @Test
    fun `stuck overview spans every guild of the session, oldest end first, and skips busy or fresh ones`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val a = db.guilds.upsert(401u, "Guild A")
                val b = db.guilds.upsert(402u, "Guild B")
                val channelA = db.channels.upsert(a.id, 501u, "voice-a")
                val channelB = db.channels.upsert(b.id, 502u, "voice-b")
                fun session(guild: UUID, channel: UUID, status: RecordingStatus, endedAt: Instant?): UUID {
                    val id = db.sessions.create(guild, channel).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    endedAt?.let {
                        db.sessions.setStartedAt(id, it.minusSeconds(600))
                        db.sessions.setEndedAt(id, it)
                    }
                    return id
                }
                // The API derives its own cutoff from the clock, so use times relative to now.
                val now = Instant.now()
                val olderInA = session(a.id, channelA.id, RecordingStatus.PROCESSING, now.minusSeconds(3600))
                val stuckInB = session(b.id, channelB.id, RecordingStatus.FINALIZING, now.minusSeconds(1800))
                val newerInA = session(a.id, channelA.id, RecordingStatus.PROCESSING, now.minusSeconds(1700))
                // Same state, but the worker still has a job: not stuck.
                val busy = session(b.id, channelB.id, RecordingStatus.PROCESSING, now.minusSeconds(3600))
                db.jobs.enqueue(
                    JobTypes.MIX_AUDIO, JsonPrimitive(busy.toString()), "MIX_AUDIO:$busy", sessionId = busy,
                )
                val fresh = session(a.id, channelA.id, RecordingStatus.FINALIZING, now.minusSeconds(60))
                val live = session(a.id, channelA.id, RecordingStatus.RECORDING, null)
                val completed = session(b.id, channelB.id, RecordingStatus.COMPLETED, now.minusSeconds(3600))

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ -> "x" }
                    }

                    suspend fun stuck(vararg guilds: UUID): List<StuckSessionResponse> {
                        val bearer = tokens.issue("42", guilds.mapTo(mutableSetOf()) { it.toString() })
                        val response = client.get("/api/v1/stuck") { bearerAuth(bearer) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        return response.json()
                    }

                    // Both guilds at once, oldest end first, with names resolved.
                    val all = stuck(a.id, b.id)
                    assertEquals(
                        listOf(olderInA.toString(), stuckInB.toString(), newerInA.toString()),
                        all.map { it.id },
                    )
                    assertEquals(listOf("Guild A", "Guild B", "Guild A"), all.map { it.guildName })
                    assertEquals(listOf("voice-a", "voice-b", "voice-a"), all.map { it.channelName })
                    assertEquals(
                        listOf(RecordingStatus.PROCESSING, RecordingStatus.FINALIZING, RecordingStatus.PROCESSING),
                        all.map { it.status },
                    )
                    assertTrue(all.all { it.endedAt != null })

                    // A session only sees its own guilds: busy, fresh, live and completed never qualify.
                    assertEquals(listOf(olderInA.toString(), newerInA.toString()), stuck(a.id).map { it.id })
                    assertEquals(listOf(stuckInB.toString()), stuck(b.id).map { it.id })
                    assertEquals(emptyList<StuckSessionResponse>(), stuck())
                }
            }
        }
    }
}
