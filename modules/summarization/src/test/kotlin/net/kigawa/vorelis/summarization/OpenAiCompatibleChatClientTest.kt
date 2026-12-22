package net.kigawa.vorelis.summarization

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID

class OpenAiCompatibleChatClientTest {
    private val baseUrl = "https://llm.example.test/v1"
    private val configuredModel = "test-chat"
    private val success = """{"model":"resolved-model","choices":[{"message":{"content":"## 議事録"}}]}"""

    @Test
    fun `posts OpenAI compatible JSON with optional Bearer and parses Markdown and model`() = runBlocking {
        val key = UUID.randomUUID().toString()
        chat(LlmConfig("$baseUrl/", key, configuredModel)) { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("$baseUrl/chat/completions", request.url.toString())
            assertTrue(request.headers[HttpHeaders.Authorization] == "Bearer $key", "Unexpected authorization header")
            assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
            assertEquals(
                Json.parseToJsonElement("""
                    {"model":"test-chat","temperature":0.2,"max_tokens":4096,
                     "messages":[{"role":"system","content":"指示"},{"role":"user","content":"会話"}],
                     "chat_template_kwargs":{"enable_thinking":false}}
                """.trimIndent()),
                Json.parseToJsonElement(request.body.toByteArray().decodeToString()),
            )
            respond(success)
        }.use { assertEquals(SummaryResult("## 議事録", "resolved-model"), it.complete("指示", "会話")) }
    }

    @Test
    fun `omits the Bearer header and retains the configured model when the response omits it`() = runBlocking {
        chat { request ->
            assertNull(request.headers[HttpHeaders.Authorization])
            respond("""{"choices":[{"message":{"content":"minutes"}}]}""")
        }.use { assertEquals(SummaryResult("minutes", configuredModel), it.complete("system", "user")) }
    }

    @Test
    fun `retries 429 and 5xx with exponential backoff no more than three times`() = runBlocking {
        val waits = mutableListOf<Long>()
        val statuses = listOf(429, 502, 429, 503).iterator()
        chat(waits = waits) { respond("upstream error", HttpStatusCode.fromValue(statuses.next())) }.use {
            val failure = assertThrows<ChatException> { it.complete("system", "user") }
            assertEquals(503, failure.status)
            assertFalse(failure.isConfigurationError)
        }
        assertFalse(statuses.hasNext())
        assertEquals(listOf(250L, 500L, 1000L), waits)
    }

    @Test
    fun `returns a successful response after a transient error`() = runBlocking {
        val waits = mutableListOf<Long>()
        var requests = 0
        chat(waits = waits) {
            if (++requests == 1) respond("rate limited", HttpStatusCode.TooManyRequests) else respond(success)
        }.use { assertEquals("## 議事録", it.complete("system", "user").markdown) }
        assertEquals(2, requests)
        assertEquals(listOf(250L), waits)
    }

    @Test
    fun `4xx fails immediately and omits the credential in the endpoint and error response`() = runBlocking {
        val key = UUID.randomUUID().toString()
        val waits = mutableListOf<Long>()
        var requests = 0
        chat(LlmConfig("$baseUrl/$key", key, configuredModel), waits) {
            requests++
            respond("Credential rejected: $key", HttpStatusCode.Unauthorized)
        }.use {
            val failure = assertThrows<ChatException> { it.complete("system", "user") }
            assertEquals(401, failure.status)
            assertTrue(failure.isConfigurationError)
            assertFalse(key in failure.stackTraceToString(), "Credentials were exposed")
            assertNull(failure.cause)
        }
        assertEquals(1, requests)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `malformed success responses do not leak contents or retry in the client`() = runBlocking {
        val key = UUID.randomUUID().toString()
        val waits = mutableListOf<Long>()
        chat(LlmConfig(baseUrl, key, configuredModel), waits) {
            respond("""{"choices":"$key"}""")
        }.use {
            val failure = assertThrows<ChatException> { it.complete("system", "user") }
            assertEquals(200, failure.status)
            assertFalse(key in failure.stackTraceToString(), "Credentials were exposed")
        }
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `times out without client retry and remains retryable at the job level`() = runBlocking {
        val waits = mutableListOf<Long>()
        val config = LlmConfig(baseUrl, model = configuredModel, timeout = Duration.ofMillis(100))
        chat(config, waits) { awaitCancellation() }.use {
            val failure = assertThrows<ChatException> { withTimeout(5_000) { it.complete("system", "user") } }
            assertNull(failure.status)
            assertFalse(failure.isConfigurationError)
        }
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `does not follow redirects with the credential`() = runBlocking {
        val waits = mutableListOf<Long>()
        var requests = 0
        chat(LlmConfig(baseUrl, UUID.randomUUID().toString(), configuredModel), waits) {
            requests++
            respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://another.example.test"))
        }.use {
            val failure = assertThrows<ChatException> { it.complete("system", "user") }
            assertEquals(307, failure.status)
        }
        assertEquals(1, requests)
        assertTrue(waits.isEmpty())
    }

    private fun chat(
        config: LlmConfig = LlmConfig(baseUrl, model = configuredModel),
        waits: MutableList<Long> = mutableListOf(),
        handler: MockRequestHandler,
    ): OpenAiCompatibleChatClient {
        val factory = object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit) = MockEngine.create {
                block()
                addHandler(handler)
            }
        }
        return OpenAiCompatibleChatClient(config, factory) { waits += it }
    }
}
