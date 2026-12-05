package net.kigawa.vorelis.transcription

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
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.util.UUID

class OpenAiCompatibleTranscriberTest {
    private val baseUrl = "https://stt.example.test/v1"
    private val model = "transcription-model"
    private val partName = Regex("""; name="?([^";\r\n]+)"?""")

    @Test
    fun `sends the audio and options as multipart and parses timestamped segments`() = runBlocking {
        val key = UUID.randomUUID().toString()
        val audio = byteArrayOf(0, -1, 3, 10)
        transcriber(TranscriberConfig("$baseUrl/", key, model, "en")) { request ->
            assertEquals(HttpMethod.Post, request.method)
            assertEquals("$baseUrl/audio/transcriptions", request.url.toString())
            assertTrue(request.headers[HttpHeaders.Authorization] == "Bearer $key", "Unexpected authorization header")
            val contentType = checkNotNull(request.body.contentType)
            assertEquals(ContentType.MultiPart.FormData, contentType.withoutParameters())
            val boundary = checkNotNull(contentType.parameter("boundary"))
            val parts = request.body.toByteArray().toString(Charsets.ISO_8859_1)
                .split("--$boundary").filter { it.startsWith("\r\n") }
                .associate { part ->
                    val (headers, value) = part.removePrefix("\r\n").removeSuffix("\r\n").split("\r\n\r\n", limit = 2)
                    val name = checkNotNull(partName.find(headers)).groupValues[1]
                    name to (headers to value)
                }
            assertEquals(setOf("file", "model", "response_format", "language"), parts.keys)
            val (headers, bytes) = parts.getValue("file")
            assertTrue("filename=\"mixed.ogg\"" in headers)
            assertTrue("audio/ogg" in headers)
            assertEquals(audio.toList(), bytes.toByteArray(Charsets.ISO_8859_1).toList())
            assertEquals(model, parts.getValue("model").second)
            assertEquals("verbose_json", parts.getValue("response_format").second)
            assertEquals("ja", parts.getValue("language").second)
            respond(
                """{"text":"こんにちは","language":"ja","duration":2.75,"task":"transcribe",
                    "segments":[{"id":0,"start":0.123,"end":2.75,"text":"こんにちは"}]}""",
            )
        }.use { stt ->
            assertEquals(
                TranscriptionResult("こんにちは", "ja", 2.75, listOf(TranscriptionSegment(123, 2750, "こんにちは"))),
                stt.transcribe(audio, "mixed.ogg", "ja"),
            )
        }
    }

    @Test
    fun `sends vad_filter only when enabled`() = runBlocking {
        transcriber(TranscriberConfig(baseUrl, model = model, vadFilter = true)) { request ->
            val body = request.body.toByteArray().decodeToString()
            assertTrue(partName.findAll(body).any { it.groupValues[1] == "vad_filter" })
            respond("""{"text":"hello"}""")
        }.use { stt -> stt.transcribe(byteArrayOf(), "mixed.ogg", null) }

        transcriber(TranscriberConfig(baseUrl, model = model)) { request ->
            val body = request.body.toByteArray().decodeToString()
            assertFalse(partName.findAll(body).any { it.groupValues[1] == "vad_filter" })
            respond("""{"text":"hello"}""")
        }.use { stt -> stt.transcribe(byteArrayOf(), "mixed.ogg", null) }
    }

    @Test
    fun `drops segments that whisper marks as repetitive loops`() = runBlocking {
        transcriber { _ ->
            respond(
                """{"text":"こんにちは 何?何?何?何?何?何?","language":"ja","duration":12.0,
                    "segments":[
                      {"start":0.0,"end":2.0,"text":"こんにちは","compression_ratio":1.6},
                      {"start":2.0,"end":10.0,"text":"何?何?何?何?何?何?","compression_ratio":31.8}
                    ]}""",
            )
        }.use { stt ->
            assertEquals(
                TranscriptionResult("こんにちは", "ja", 12.0, listOf(TranscriptionSegment(0, 2000, "こんにちは"))),
                stt.transcribe(byteArrayOf(), "mixed.ogg", "ja"),
            )
        }
    }

    @Test
    fun `accepts text only and omits unset credentials and language`() = runBlocking {
        transcriber { request ->
            assertNull(request.headers[HttpHeaders.Authorization])
            assertFalse(partName.findAll(request.body.toByteArray().decodeToString()).any { it.groupValues[1] == "language" })
            respond("""{"text":"hello"}""")
        }.use { stt ->
            assertEquals(
                TranscriptionResult("hello", null, null, emptyList()),
                stt.transcribe(byteArrayOf(), "mixed.ogg", null),
            )
        }
    }

    @Test
    fun `retries a 429 and returns the successful response`() = runBlocking {
        val waits = mutableListOf<Long>()
        var requests = 0
        transcriber(waits = waits) {
            if (++requests == 1) respond("rate limited", HttpStatusCode.TooManyRequests)
            else respond("""{"text":"ok","segments":null}""")
        }.use { stt ->
            assertEquals("ok", stt.transcribe(byteArrayOf(), "mixed.ogg", null).text)
        }
        assertEquals(2, requests)
        assertEquals(listOf(250L), waits)
    }

    @Test
    fun `retries 5xx at most three times with exponential backoff`() = runBlocking {
        val waits = mutableListOf<Long>()
        var requests = 0
        transcriber(waits = waits) {
            requests++
            respond("unavailable", HttpStatusCode.ServiceUnavailable)
        }.use { stt ->
            val failure = assertThrows<TranscriptionException> { stt.transcribe(byteArrayOf(), "mixed.ogg", null) }
            assertEquals(503, failure.status)
            assertFalse(failure.isConfigurationError)
        }
        assertEquals(4, requests)
        assertEquals(listOf(250L, 500L, 1000L), waits)
    }

    @Test
    fun `401 fails immediately without exposing the credentials or response body`() = runBlocking {
        val key = UUID.randomUUID().toString()
        val waits = mutableListOf<Long>()
        var requests = 0
        transcriber(TranscriberConfig(baseUrl, key, model), waits) {
            requests++
            respond("Credential rejected: $key", HttpStatusCode.Unauthorized)
        }.use { stt ->
            val failure = assertThrows<TranscriptionException> { stt.transcribe(byteArrayOf(), "mixed.ogg", null) }
            assertEquals(401, failure.status)
            assertTrue(failure.isConfigurationError)
            assertFalse(key in failure.stackTraceToString(), "Credentials were exposed")
            assertEquals("STT request failed for $baseUrl/audio/transcriptions (HTTP status 401)", failure.message)
        }
        assertEquals(1, requests)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `decoding failures hide response contents and are never retried`() = runBlocking {
        val key = UUID.randomUUID().toString()
        val waits = mutableListOf<Long>()
        transcriber(TranscriberConfig(baseUrl, key, model), waits) {
            respond("""{"text":[$key]}""")
        }.use { stt ->
            val failure = assertThrows<TranscriptionException> { stt.transcribe(byteArrayOf(), "mixed.ogg", null) }
            assertEquals(200, failure.status)
            assertFalse(key in failure.stackTraceToString(), "Credentials were exposed")
        }
        assertTrue(waits.isEmpty())
    }

    @Test
    fun `request timeout fails with no HTTP status and no client retry`() = runBlocking {
        val waits = mutableListOf<Long>()
        val config = TranscriberConfig(baseUrl, model = model, timeout = Duration.ofMillis(100))
        transcriber(config, waits) { awaitCancellation() }.use { stt ->
            val failure = assertThrows<TranscriptionException> {
                withTimeout(5_000) { stt.transcribe(byteArrayOf(), "mixed.ogg", null) }
            }
            assertNull(failure.status)
            assertEquals(
                "STT request failed for $baseUrl/audio/transcriptions (HTTP status unavailable)",
                failure.message,
            )
        }
        assertTrue(waits.isEmpty())
    }

    private fun transcriber(
        config: TranscriberConfig = TranscriberConfig(baseUrl, model = model),
        waits: MutableList<Long> = mutableListOf(),
        handler: MockRequestHandler,
    ): OpenAiCompatibleTranscriber {
        val factory = object : HttpClientEngineFactory<MockEngineConfig> {
            override fun create(block: MockEngineConfig.() -> Unit) = MockEngine.create {
                block()
                addHandler(handler)
            }
        }
        return OpenAiCompatibleTranscriber(config, factory) { waits += it }
    }
}
