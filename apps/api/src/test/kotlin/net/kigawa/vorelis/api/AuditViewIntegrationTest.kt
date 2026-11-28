package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.DatabaseConfig
import net.kigawa.vorelis.persistence.MariaDbPersistence
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.testcontainers.mariadb.MariaDBContainer
import java.time.Instant
import java.util.UUID

class AuditViewIntegrationTest {
    @Test
    fun `search filters pages and isolates tenants in MariaDB`() {
        MariaDBContainer("mariadb:11.8").withPassword(UUID.randomUUID().toString()).use { mariaDb ->
            mariaDb.start()
            val config = DatabaseConfig(
                mariaDb.host, mariaDb.getMappedPort(3306), mariaDb.databaseName, mariaDb.username, mariaDb.password,
            )
            MariaDbPersistence.open(config).use { db ->
                val a = db.guilds.upsert(101u, "Guild A")
                val b = db.guilds.upsert(102u, "Guild B")
                val actions = listOf("consent.granted", "consent.revoked", "auth.login", "consentXgranted", "recording_x")
                actions.forEach { db.auditLogs.record(a.id, 42uL, it, buildJsonObject { put("n", it) }) }
                db.auditLogs.record(b.id, 7uL, "consent.granted", buildJsonObject { put("secret", "other-tenant") })

                val all = db.auditLogs.search(a.id, 100, 0)
                assertEquals(5, all.size)
                assertEquals(all.map { it.createdAt }.sortedDescending(), all.map { it.createdAt })
                assertEquals(2, db.auditLogs.search(a.id, 100, 0, "consent.", true).size)
                assertEquals(listOf("auth.login"), db.auditLogs.search(a.id, 100, 0, "auth.login").map { it.action })
                assertEquals(0, db.auditLogs.search(a.id, 100, 0, "consent").size)
                assertEquals(0, db.auditLogs.search(a.id, 100, 0, "consent_", true).size) // "_" is literal, not a wildcard
                assertEquals(1, db.auditLogs.search(a.id, 100, 0, "recording_", true).size)
                assertEquals(all.drop(2).take(2), db.auditLogs.search(a.id, 2, 2))
                val now = Instant.now()
                assertEquals(5, db.auditLogs.search(a.id, 100, 0, from = now.minusSeconds(3600), to = now.plusSeconds(3600)).size)
                assertEquals(0, db.auditLogs.search(a.id, 100, 0, from = now.plusSeconds(3600)).size)
                assertEquals(0, db.auditLogs.search(a.id, 100, 0, to = now.minusSeconds(3600)).size)

                testApplication {
                    val tokens = SessionTokens(testSecret())
                    application {
                        apiModule(
                            testWeb, DiscordAuthorization(testSecret(), "client", testWeb.callbackUri), tokens,
                            FakeDiscordOAuth(), MariaDbRecordingReads(db), ApiMetrics(),
                        ) { _, _, _ -> "https://s3.example.test/signed" }
                    }
                    val manager = tokens.issue("42", setOf(a.id.toString(), b.id.toString()), setOf(a.id.toString()))
                    val ok = client.get("/api/v1/guilds/${a.id}/audit-logs?action=consent.&limit=1") { bearerAuth(manager) }
                    assertEquals(HttpStatusCode.OK, ok.status)
                    assertEquals(1, ok.json<List<AuditLogResponse>>().size)
                    val other = client.get("/api/v1/guilds/${b.id}/audit-logs") { bearerAuth(manager) }
                    assertEquals(HttpStatusCode.Forbidden, other.status)
                }
            }
        }
    }
}
