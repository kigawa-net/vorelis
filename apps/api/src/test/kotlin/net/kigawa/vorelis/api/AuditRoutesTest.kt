package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import java.util.UUID

class AuditRoutesTest {
    private class Entry(val guildId: UUID?, val actor: ULong?, val action: String, val details: JsonObject)

    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val session = tokens.issue("42", setOf(reads.guildA.id.toString()))
    private val entries = mutableListOf<Entry>()

    private fun withApi(sink: AuditSink, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, FakeDiscordOAuth(), reads, ApiMetrics(), sink,
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    private val recorder = AuditSink { guildId, actor, action, details -> entries += Entry(guildId, actor, action, details) }

    @Test
    fun `login download and denied access are recorded without secrets`() = withApi(recorder) {
        val browser = createClient { followRedirects = false }
        val login = browser.get("/api/v1/auth/discord/login")
        val state = Url(checkNotNull(login.headers[HttpHeaders.Location])).parameters["state"]
        val callback = browser.get("/api/v1/auth/discord/callback") {
            parameter("code", "test-code")
            parameter("state", state)
            header(HttpHeaders.Cookie, checkNotNull(login.headers[HttpHeaders.SetCookie]).substringBefore(';'))
        }
        assertEquals(HttpStatusCode.Found, callback.status)
        client.get("/api/v1/recordings/${reads.recordingA.id}/exports/${reads.exportA.id}/download") { bearerAuth(session) }
        client.get("/api/v1/recordings/${reads.recordingB.id}") { bearerAuth(session) }
        client.get("/api/v1/recordings/${UUID.randomUUID()}") { bearerAuth(session) }
        client.get("/api/v1/guilds/${reads.guildB.id}/channels") { bearerAuth(session) }

        assertEquals(listOf("auth.login", "export.download", "access.denied", "access.denied"), entries.map { it.action })
        val (loginEntry, download, denyRecording, denyGuild) = entries
        assertEquals(42uL, loginEntry.actor)
        assertEquals("""{"guildCount":1}""", loginEntry.details.toString())
        assertEquals(reads.guildA.id, download.guildId)
        assertEquals(
            """{"recordingId":"${reads.recordingA.id}","exportId":"${reads.exportA.id}"}""", download.details.toString(),
        )
        assertEquals(reads.guildB.id, denyRecording.guildId)
        assertEquals(
            """{"path":"/api/v1/recordings/{id}","reason":"recording_other_guild","recordingId":"${reads.recordingB.id}"}""",
            denyRecording.details.toString(),
        )
        assertEquals(
            """{"path":"/api/v1/guilds/{guildId}/channels","reason":"guild_not_member"}""", denyGuild.details.toString(),
        )
        assertEquals(42uL, denyGuild.actor)
        val all = entries.joinToString { it.details.toString() }
        assertFalse(all.contains(session) || all.contains("fake-discord-token") || all.contains(reads.guildB.id.toString()))
    }

    @Test
    fun `audit write failures do not fail the request`() = withApi({ _, _, _, _ -> error("db down") }) {
        val download = client.get("/api/v1/recordings/${reads.recordingA.id}/exports/${reads.exportA.id}/download") {
            bearerAuth(session)
        }
        assertEquals(HttpStatusCode.OK, download.status)
        assertError(client.get("/api/v1/recordings/${reads.recordingB.id}") { bearerAuth(session) }, HttpStatusCode.NotFound, "not_found")
        assertError(client.get("/api/v1/guilds/${reads.guildB.id}/channels") { bearerAuth(session) }, HttpStatusCode.Forbidden, "forbidden")
    }
}
