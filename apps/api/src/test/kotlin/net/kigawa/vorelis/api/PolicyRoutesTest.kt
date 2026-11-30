package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import net.kigawa.vorelis.persistence.StoredPolicies
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class PolicyRoutesTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val guilds = setOf(reads.guildA.id.toString(), reads.guildB.id.toString())
    private val manager = tokens.issue("42", guilds, setOf(reads.guildA.id.toString()))
    private val member = tokens.issue("43", guilds)
    private val audits = mutableListOf<Pair<String, JsonObject>>()
    private var default: JsonObject? = null
    private val overrides = mutableMapOf<UUID, JsonObject>()
    private val saves = mutableListOf<Pair<UUID?, JsonObject>>()
    private val store = object : PolicyStore {
        override fun stored(guildId: UUID) = StoredPolicies(default, overrides.toMap())
        override fun save(guildId: UUID, channelId: UUID?, settings: JsonObject) {
            saves += channelId to settings
            if (channelId == null) default = settings else overrides[channelId] = settings
        }
        override fun deleteOverride(guildId: UUID, channelId: UUID) { overrides.remove(channelId) }
    }
    private val url = "/api/v1/guilds/${reads.guildA.id}/policies"

    private fun withApi(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, FakeDiscordOAuth(), reads, ApiMetrics(),
                AuditSink { _, _, action, details -> audits += action to details }, policies = store,
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    private suspend fun ApplicationTestBuilder.put(body: String, vararg headers: Pair<String, String>, token: String = manager) =
        client.put(url) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            headers.forEach { (k, v) -> header(k, v) }
            setBody(body)
        }

    private suspend fun fields(response: HttpResponse) = Json.parseToJsonElement(response.bodyAsText())
        .jsonObject["error"]!!.jsonObject["fields"]!!.jsonObject.keys

    @Test
    fun `get returns built-in default when nothing is stored and requires manage`() = withApi {
        assertError(client.get(url), HttpStatusCode.Unauthorized, "unauthorized")
        assertError(client.get(url) { bearerAuth(member) }, HttpStatusCode.Forbidden, "forbidden")
        assertError(client.get("/api/v1/guilds/${reads.guildB.id}/policies") { bearerAuth(manager) }, HttpStatusCode.Forbidden, "forbidden")
        val body = client.get(url) { bearerAuth(manager) }.json<PoliciesResponse>()
        assertEquals(false, body.configured)
        assertEquals(false, body.default.enabled)
        assertEquals(1, body.default.minimumMembers)
        assertEquals(null, body.default.maximumDurationSeconds)
        assertTrue(body.overrides.isEmpty())
    }

    @Test
    fun `put saves default and channel override then get resolves both IDs`() = withApi {
        val ok = put("""{"settings":{"enabled":true,"minimumMembers":2,"targetChannels":["201"],"maximumDurationSeconds":3600}}""")
        assertEquals(HttpStatusCode.OK, ok.status)
        val channel = reads.channelA
        val override = put("""{"channelId":"${channel.id}","settings":{"minimumMembers":3}}""")
        assertEquals(HttpStatusCode.OK, override.status)
        val body = client.get(url) { bearerAuth(manager) }.json<PoliciesResponse>()
        assertTrue(body.configured)
        assertEquals(listOf("201"), body.default.targetChannels)
        val item = body.overrides.single()
        assertEquals(channel.id.toString(), item.channelId)
        assertEquals("201", item.discordChannelId)
        assertEquals(3, item.settings.minimumMembers)
        assertEquals(true, item.settings.enabled) // inherited from the default
        assertEquals("""{"minimumMembers":3}""", item.overrides.toString())
        assertEquals(listOf("policy.update", "policy.update"), audits.map { it.first })
        assertEquals("""{"enabled":true}""", audits[0].second.toString())
        assertEquals("""{"channelId":"${channel.id}"}""", audits[1].second.toString())
    }

    @Test
    fun `empty channel override resets it to the default`() = withApi {
        put("""{"channelId":"${reads.channelA.id}","settings":{"enabled":true}}""")
        assertEquals(1, overrides.size)
        assertEquals(HttpStatusCode.OK, put("""{"channelId":"${reads.channelA.id}","settings":{}}""").status)
        assertTrue(overrides.isEmpty())
    }

    @Test
    fun `validation errors are 400 with the offending fields and nothing is saved`() = withApi {
        val bad = put("""{"settings":{"minimumMembers":0,"startDelaySeconds":"x","targetChannels":["abc"],"bogus":1}}""")
        assertEquals(HttpStatusCode.BadRequest, bad.status)
        assertEquals(setOf("settings.minimumMembers", "settings.startDelaySeconds", "settings.targetChannels", "settings.bogus"), fields(bad))
        assertEquals("validation_failed", Json.parseToJsonElement(bad.bodyAsText()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        assertEquals(setOf("channelId"), fields(put("""{"channelId":"nope","settings":{}}""")))
        assertEquals(setOf("settings"), fields(put("""{"channelId":null}""")))
        assertError(put("not json"), HttpStatusCode.BadRequest, "bad_request")
        // channel of another guild
        val other = reads.channels(reads.guildB.id).single().id
        assertEquals(setOf("channelId"), fields(put("""{"channelId":"$other","settings":{"enabled":true}}""")))
        assertTrue(saves.isEmpty() && audits.isEmpty())
    }

    @Test
    fun `put requires manage and same origin`() = withApi {
        assertError(put("""{"settings":{"enabled":true}}""", token = member), HttpStatusCode.Forbidden, "forbidden")
        assertError(put("""{"settings":{"enabled":true}}""", "Sec-Fetch-Site" to "cross-site"), HttpStatusCode.Forbidden, "forbidden")
        assertError(put("""{"settings":{"enabled":true}}""", HttpHeaders.Origin to "https://evil.example"), HttpStatusCode.Forbidden, "forbidden")
        assertEquals(HttpStatusCode.OK, put("""{"settings":{"enabled":true}}""", HttpHeaders.Origin to testWeb.origin).status)
        assertEquals(1, saves.size)
    }
}
