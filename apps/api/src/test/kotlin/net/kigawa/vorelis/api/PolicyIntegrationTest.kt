package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.util.UUID

class PolicyIntegrationTest {
    @Test
    fun `policies round trip through MariaDB with per-guild isolation`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password)
            MariaDbPersistence.open(config).use { db ->
                val a = db.guilds.upsert(101u, "Guild A")
                val b = db.guilds.upsert(102u, "Guild B")
                val ca = db.channels.upsert(a.id, 201u, "voice-a")
                val cb = db.channels.upsert(b.id, 202u, "voice-b")
                testApplication {
                    val tokens = SessionTokens(testSecret())
                    application {
                        apiModule(
                            testWeb, DiscordAuthorization(testSecret(), "client", testWeb.callbackUri), tokens,
                            FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(), AuditSink { g, u, action, d ->
                                db.auditLogs.record(g, u, action, d)
                            }, policies = MariaDbPolicyStore(db),
                        ) { _, _, _ -> "https://s3.example.test/signed" }
                    }
                    val manager = tokens.issue("42", setOf(a.id.toString(), b.id.toString()), setOf(a.id.toString()))
                    val url = "/api/v1/guilds/${a.id}/policies"
                    suspend fun put(body: String) = client.put(url) {
                        bearerAuth(manager); contentType(ContentType.Application.Json); setBody(body)
                    }
                    assertEquals(HttpStatusCode.OK, put("""{"settings":{"enabled":true,"targetChannels":["201"],"excludedUsers":["7"]}}""").status)
                    assertEquals(HttpStatusCode.OK, put("""{"channelId":"${ca.id}","settings":{"enabled":false}}""").status)
                    assertEquals(HttpStatusCode.BadRequest, put("""{"channelId":"${cb.id}","settings":{"enabled":false}}""").status)
                    assertEquals(HttpStatusCode.BadRequest, put("""{"settings":{"stopDelaySeconds":-1}}""").status)

                    val body = client.get(url) { bearerAuth(manager) }.json<PoliciesResponse>()
                    assertEquals(true, body.default.enabled)
                    assertEquals(listOf("7"), body.default.excludedUsers)
                    assertEquals(false, body.overrides.single().settings.enabled)
                    assertEquals(listOf("201"), body.overrides.single().settings.targetChannels)

                    assertEquals(HttpStatusCode.OK, put("""{"channelId":"${ca.id}","settings":{}}""").status)
                    assertEquals(0, client.get(url) { bearerAuth(manager) }.json<PoliciesResponse>().overrides.size)
                    assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/guilds/${b.id}/policies") { bearerAuth(manager) }.status)

                    val logs = db.auditLogs.search(a.id, 10, 0, "policy.update")
                    assertEquals(3, logs.size)
                    assertEquals(setOf("channelId", "enabled"), logs.flatMap { it.details.keys }.toSet())
                }
            }
        }
    }
}
