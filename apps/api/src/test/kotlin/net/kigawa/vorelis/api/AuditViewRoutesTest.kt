package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.AuditLog
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class AuditViewRoutesTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val guilds = setOf(reads.guildA.id.toString(), reads.guildB.id.toString())
    private val manager = tokens.issue("42", guilds, setOf(reads.guildA.id.toString()))
    private val member = tokens.issue("43", guilds)
    private val denials = mutableListOf<String>()

    private fun withApi(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, FakeDiscordOAuth(), reads, ApiMetrics(),
                AuditSink { _, _, action, details -> if (action == "access.denied") denials += details["reason"].toString() },
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    private fun log(action: String, details: JsonObject = JsonObject(emptyMap())) =
        AuditLog(UUID.randomUUID(), reads.guildA.id, 42uL, action, details, Instant.parse("2026-01-02T03:04:05Z"))

    @Test
    fun `manage is required and tenant is isolated`() = withApi {
        val url = "/api/v1/guilds/${reads.guildA.id}/audit-logs"
        assertError(client.get(url), HttpStatusCode.Unauthorized, "unauthorized")
        assertError(client.get(url) { bearerAuth(member) }, HttpStatusCode.Forbidden, "forbidden")
        // manager of A cannot read B, even though B is a joined guild
        assertError(client.get("/api/v1/guilds/${reads.guildB.id}/audit-logs") { bearerAuth(manager) }, HttpStatusCode.Forbidden, "forbidden")
        assertError(client.get("/api/v1/guilds/${UUID.randomUUID()}/audit-logs") { bearerAuth(manager) }, HttpStatusCode.Forbidden, "forbidden")
        assertTrue(reads.auditQueries.isEmpty())
        assertEquals(listOf("\"guild_not_manage\"", "\"guild_not_manage\"", "\"guild_not_member\""), denials)
    }

    @Test
    fun `lists newest first as returned with defaults and filters`() = withApi {
        reads.auditResult = listOf(log("consent.granted", buildJsonObject { put("k", "v") }))
        val response = client.get("/api/v1/guilds/${reads.guildA.id}/audit-logs") { bearerAuth(manager) }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.json<List<AuditLogResponse>>().single()
        assertEquals("consent.granted", body.action)
        assertEquals("42", body.actorUserId)
        assertEquals("2026-01-02T03:04:05Z", body.createdAt)
        assertEquals("""{"k":"v"}""", body.details.toString())
        val defaults = reads.auditQueries.single()
        assertEquals(50, defaults.limit)
        assertEquals(0L, defaults.offset)
        assertNull(defaults.action)

        client.get(
            "/api/v1/guilds/${reads.guildA.id}/audit-logs?limit=200&offset=5&action=consent.&from=2026-01-01T00:00:00Z&to=2026-02-01T09:00:00%2B09:00",
        ) { bearerAuth(manager) }
        val filtered = reads.auditQueries.last()
        assertEquals(200, filtered.limit)
        assertEquals(5L, filtered.offset)
        assertEquals("consent.", filtered.action)
        assertTrue(filtered.prefix)
        assertEquals(Instant.parse("2026-01-01T00:00:00Z"), filtered.from)
        assertEquals(Instant.parse("2026-02-01T00:00:00Z"), filtered.to)

        client.get("/api/v1/guilds/${reads.guildA.id}/audit-logs?action=auth.login") { bearerAuth(manager) }
        assertEquals(false, reads.auditQueries.last().prefix)
    }

    @Test
    fun `invalid parameters are rejected`() = withApi {
        for (query in listOf(
            "limit=0", "limit=201", "limit=x", "offset=-1", "action=A%25", "action=a b", "from=yesterday",
            "from=2026-02-01T00:00:00Z&to=2026-01-01T00:00:00Z",
        )) {
            assertError(
                client.get("/api/v1/guilds/${reads.guildA.id}/audit-logs?$query") { bearerAuth(manager) },
                HttpStatusCode.BadRequest, "bad_request",
            )
        }
        assertTrue(reads.auditQueries.isEmpty())
    }

    @Test
    fun `me exposes manage guilds`() = withApi {
        val me = client.get("/api/v1/me") { bearerAuth(manager) }.json<MeResponse>()
        assertEquals(setOf(reads.guildA.id.toString()), me.manageGuildIds)
    }
}
