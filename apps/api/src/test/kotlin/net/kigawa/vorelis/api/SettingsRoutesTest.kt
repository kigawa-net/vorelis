package net.kigawa.vorelis.api

import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import net.kigawa.vorelis.auth.DiscordAuthorization
import net.kigawa.vorelis.auth.SessionTokens
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class SettingsRoutesTest {
    private val reads = ApiRoutesTest.FakeRecordingReads()
    private val tokens = SessionTokens(testSecret())
    private val authorization = DiscordAuthorization(testSecret(), "client", testWeb.callbackUri)
    private val member = tokens.issue("43", setOf(reads.guildA.id.toString()))

    private fun withApi(settings: SettingsResponse, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            apiModule(
                testWeb, authorization, tokens, FakeDiscordOAuth(), reads, ApiMetrics(),
                settings = settings,
            ) { _, _, _ -> "https://s3.example.test/signed" }
        }
        block()
    }

    @Test
    fun `requires authentication but not guild management`() = withApi(SettingsResponse.fromEnvironment(emptyMap())) {
        assertError(client.get("/api/v1/settings"), HttpStatusCode.Unauthorized, "unauthorized")
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/settings") { bearerAuth(member) }.status)
    }

    @Test
    fun `defaults when nothing is configured`() {
        val s = SettingsResponse.fromEnvironment(emptyMap())
        assertEquals("0.0.0-dev", s.version)
        assertEquals(RetentionSettings(false, 0, 3600), s.retention)
        assertFalse(s.stt.enabled)
        assertFalse(s.summary.enabled)
        assertFalse(s.webhook.configured)
        assertFalse(s.metrics.enabled)
        assertEquals(RecordingSettings(null, null, null), s.recording)
    }

    @Test
    fun `maps environment values and ignores malformed ones`() {
        val s = SettingsResponse.fromEnvironment(
            mapOf(
                "VORELIS_RETENTION_DAYS" to "30", "VORELIS_RETENTION_SWEEP_SECONDS" to "600",
                "VORELIS_STT_ENABLED" to "true", "VORELIS_SUMMARY_ENABLED" to "true",
                "VORELIS_SEGMENT_SECONDS" to "45", "VORELIS_RECONNECT_ATTEMPTS" to "abc",
                "VORELIS_GAP_MIN_MILLIS" to "250",
            ),
            "1.2.3",
        )
        assertEquals("1.2.3", s.version)
        assertEquals(RetentionSettings(true, 30, 600), s.retention)
        assertEquals(true, s.stt.enabled)
        assertEquals(true, s.summary.enabled)
        assertEquals(RecordingSettings(45, null, 250), s.recording)
    }

    @Test
    fun `never exposes secrets`() {
        val secrets = listOf("https://hooks.example.test/hidden-path", "webhook-secret-xyz", "stt-key-abc", "llm-key-def", "metrics-token-ghi", "discord-token-jkl")
        val env = mapOf(
            "VORELIS_WEBHOOK_URL" to secrets[0], "VORELIS_WEBHOOK_SECRET" to secrets[1],
            "VORELIS_STT_API_KEY" to secrets[2], "VORELIS_LLM_API_KEY" to secrets[3],
            "VORELIS_METRICS_TOKEN" to secrets[4], "VORELIS_TOKEN" to secrets[5],
            "VORELIS_STT_ENABLED" to "true",
        )
        val settings = SettingsResponse.fromEnvironment(env)
        assertEquals(true, settings.webhook.configured)
        assertEquals(true, settings.metrics.enabled)
        withApi(settings) {
            val body = client.get("/api/v1/settings") { bearerAuth(member) }.bodyAsText()
            secrets.forEach { assertFalse(body.contains(it), "leaked $it") }
            assertFalse(body.contains("hooks.example.test"))
        }
    }
}
