package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.persistence.RecordingSession
import net.kigawa.vorelis.persistence.RecordingStatus
import net.kigawa.vorelis.persistence.SegmentMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Instant
import java.util.UUID

class RecordingSilentIntegrationTest {
    @Test
    fun `silent filter returns only completed sessions with tracks but no segments, with the silent flag`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val guild = db.guilds.upsert(701u, "Guild S")
                val channel = db.channels.upsert(guild.id, 801u, "voice-s")
                fun session(status: RecordingStatus, endedAgoSeconds: Long): RecordingSession {
                    val id = db.sessions.create(guild.id, channel.id).id
                    db.sessions.transition(id, RecordingStatus.IDLE, status)
                    val ended = Instant.now().minusSeconds(endedAgoSeconds)
                    db.sessions.setStartedAt(id, ended.minusSeconds(600))
                    db.sessions.setEndedAt(id, ended)
                    return checkNotNull(db.sessions.find(id))
                }
                // Tracks arrived but nothing was stored: the definition of silent.
                val silent = session(RecordingStatus.COMPLETED, 1800)
                db.tracks.upsert(silent.id, 7u, 1u)
                // A stored segment clears the flag …
                val voiced = session(RecordingStatus.COMPLETED, 1800)
                val track = db.tracks.upsert(voiced.id, 7u, 1u)
                db.segments.register(SegmentMetadata(voiced.id, track.id, 0, "obj", 10, 100, 0, 1000))
                // … as do a missing track and a non-terminal status.
                val trackless = session(RecordingStatus.COMPLETED, 1800)
                val processing = session(RecordingStatus.PROCESSING, 1800)
                db.tracks.upsert(processing.id, 7u, 1u)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db)) { _, _, _ -> "x" }
                    }
                    val bearer = tokens.issue("42", setOf(guild.id.toString()))
                    suspend fun list(query: String): List<RecordingSummary> {
                        val response = client.get("/api/v1/recordings?guildId=${guild.id}$query") { bearerAuth(bearer) }
                        assertEquals(HttpStatusCode.OK, response.status)
                        return response.json()
                    }

                    val all = list("")
                    assertEquals(4, all.size)
                    assertEquals(setOf(silent.id.toString()), all.filter { it.silent }.map { it.id }.toSet())

                    val filtered = list("&silent=true")
                    assertEquals(listOf(silent.id.toString()), filtered.map { it.id })
                    assertTrue(filtered.single().silent)

                    val notSilent = list("&silent=false")
                    assertEquals(
                        setOf(voiced.id.toString(), trackless.id.toString(), processing.id.toString()),
                        notSilent.map { it.id }.toSet(),
                    )
                    assertEquals(emptySet<String>(), notSilent.filter { it.silent }.map { it.id }.toSet())

                    // The detail carries the same flag without extra requests.
                    val detail = client.get("/api/v1/recordings/${silent.id}") { bearerAuth(bearer) }
                    assertEquals(HttpStatusCode.OK, detail.status)
                    assertTrue(detail.json<RecordingDetail>().silent)
                    val voicedDetail = client.get("/api/v1/recordings/${voiced.id}") { bearerAuth(bearer) }
                    assertFalse(voicedDetail.json<RecordingDetail>().silent)
                }
            }
        }
    }
}
