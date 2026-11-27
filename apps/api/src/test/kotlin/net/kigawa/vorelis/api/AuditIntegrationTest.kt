package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import net.kigawa.vorelis.storage.api.ExportKey
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.util.UUID

class AuditIntegrationTest {
    @Test
    fun `login download and denied access are persisted in MariaDB`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val a = db.guilds.upsert(101u, "Guild A")
                val b = db.guilds.upsert(102u, "Guild B")
                val channelA = db.channels.upsert(a.id, 201u, "voice-a")
                val channelB = db.channels.upsert(b.id, 202u, "voice-b")
                val recordingA = db.sessions.create(a.id, channelA.id).id
                val recordingB = db.sessions.create(b.id, channelB.id).id
                val keyA = ExportKey(a.discordId, channelA.discordId, recordingA, "mix.ogg")
                val exportA = db.exports.register(recordingA, "ogg", keyA.toString(), 4)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
                    application {
                        apiModule(
                            testWeb, authorization, tokens, FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                            RepositoryAuditSink(db.auditLogs),
                        ) { _, _, _ -> "https://s3.example.test/signed" }
                    }
                    val browser = createClient { followRedirects = false }
                    val login = browser.get("/api/v1/auth/discord/login")
                    val state = Url(checkNotNull(login.headers[HttpHeaders.Location])).parameters["state"]
                    val callback = browser.get("/api/v1/auth/discord/callback") {
                        parameter("code", "test-code")
                        parameter("state", state)
                        header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
                    }
                    assertEquals(HttpStatusCode.Found, callback.status)
                    val session = tokens.issue("42", setOf(a.id.toString()))
                    val download = client.get("/api/v1/recordings/$recordingA/exports/${exportA.id}/download") { bearerAuth(session) }
                    assertEquals(HttpStatusCode.OK, download.status)
                    assertEquals(
                        HttpStatusCode.NotFound,
                        client.get("/api/v1/recordings/$recordingB") { bearerAuth(session) }.status,
                    )
                }

                val downloadLogs = db.auditLogs.listBySession(recordingA)
                assertEquals(listOf("export.download"), downloadLogs.map { it.action })
                assertEquals(a.id, downloadLogs.single().guildId)
                assertEquals(42uL, downloadLogs.single().actorUserId)
                assertEquals(exportA.id.toString(), downloadLogs.single().details["exportId"].toString().trim('"'))
                val denied = db.auditLogs.listBySession(recordingB).single()
                assertEquals("access.denied", denied.action)
                assertEquals(b.id, denied.guildId)
                assertEquals(42uL, denied.actorUserId)
                assertEquals(
                    """{"path":"/api/v1/recordings/{id}","reason":"recording_other_guild","recordingId":"$recordingB"}""",
                    denied.details.toString(),
                )
                val rows = auditRows(mariaDb)
                assertTrue(rows.contains("auth.login|42|{\"guildCount\":1}"), rows.toString())
            }
        }
    }

    private fun auditRows(container: MariaDBContainer): List<String> =
        java.sql.DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { c ->
            c.createStatement().use { s ->
                s.executeQuery("SELECT action, actor_user_id, details FROM audit_logs").use { rs ->
                    buildList { while (rs.next()) add("${rs.getString(1)}|${rs.getString(2)}|${rs.getString(3)}") }
                }
            }
        }
}
