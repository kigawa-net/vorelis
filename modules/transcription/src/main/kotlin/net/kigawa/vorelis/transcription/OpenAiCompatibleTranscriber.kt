package net.kigawa.vorelis.transcription

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong

class OpenAiCompatibleTranscriber internal constructor(
    private val config: TranscriberConfig,
    engine: HttpClientEngineFactory<*>,
    private val backoff: suspend (Long) -> Unit = { delay(it) },
) : Transcriber, AutoCloseable {
    constructor(config: TranscriberConfig) : this(config, CIO)

    private val endpoint = "${config.baseUrl.trimEnd('/')}/audio/transcriptions"
    private val apiKey = config.apiKey?.takeIf(String::isNotBlank)
    private val diagnosticUrl = apiKey?.let { endpoint.replace(it, "[redacted]") } ?: endpoint
    private val client = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = config.timeout.toMillis()
            connectTimeoutMillis = config.timeout.toMillis()
            socketTimeoutMillis = config.timeout.toMillis()
        }
    }

    override suspend fun transcribe(audio: ByteArray, filename: String, language: String?): TranscriptionResult {
        require(filename.isNotBlank() && filename.none { it.isISOControl() || it == '"' || it == '\\' }) {
            "Invalid transcription filename"
        }
        repeat(MAX_RETRIES) { attempt ->
            try {
                return request(audio, filename, language ?: config.language)
            } catch (failure: TranscriptionException) {
                if (!failure.retryableHttpStatus) throw failure
                backoff(250L shl attempt)
            }
        }
        return request(audio, filename, language ?: config.language)
    }

    private suspend fun request(audio: ByteArray, filename: String, language: String?): TranscriptionResult {
        var status: Int? = null
        try {
            return client.preparePost(endpoint) {
                apiKey?.let { bearerAuth(it) }
                setBody(MultiPartFormDataContent(formData {
                    append("file", audio, Headers.build {
                        val contentType = if (filename.endsWith(".ogg", ignoreCase = true)) "audio/ogg"
                        else ContentType.Application.OctetStream.toString()
                        append(HttpHeaders.ContentType, contentType)
                        append(HttpHeaders.ContentDisposition, "filename=\"$filename\"")
                    })
                    append("model", config.model)
                    append("response_format", "verbose_json")
                    language?.let { append("language", it) }
                    if (config.vadFilter) append("vad_filter", "true")
                }))
            }.execute { response ->
                status = response.status.value
                if (response.status.value !in 200..299) throw TranscriptionException(diagnosticUrl, status)
                val body = json.decodeFromString<VerboseResponse>(response.bodyAsText())
                // Whisper の幻覚（同じ語の異常な繰り返し）を保存前に落とす。
                var droppedLoop = false
                val rawSegments = body.segments.orEmpty().mapNotNull { segment ->
                    require(segment.start.isFinite() && segment.end.isFinite() &&
                        segment.start >= 0 && segment.end >= segment.start)
                    // compression_ratio は faster-whisper が付ける繰り返し度。2.4 を超えるのは
                    // 「何?何?何?」のようなループなので、本文の形によらず落とす。
                    if ((segment.compression_ratio ?: 0.0) > MAX_COMPRESSION_RATIO) {
                        droppedLoop = true
                        return@mapNotNull null
                    }
                    val text = TranscriptSanitizer.sanitize(segment.text)
                    if (text.isBlank()) null else TranscriptionSegment(
                        (segment.start * 1000).roundToLong(),
                        (segment.end * 1000).roundToLong(),
                        text,
                    )
                }
                val segments = TranscriptSanitizer.sanitizeSegments(rawSegments)
                val text = if (droppedLoop || segments.size != rawSegments.size) {
                    // 落としたセグメントの本文も残さないよう、残ったセグメントから組み直す。
                    TranscriptSanitizer.sanitize(segments.joinToString(" ") { it.text })
                } else {
                    TranscriptSanitizer.sanitize(body.text)
                }
                TranscriptionResult(text, body.language, body.duration, segments)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: TranscriptionException) {
            throw failure
        } catch (_: Exception) {
            // HTTP and decoding exceptions can include request headers or excerpts of the response.
            throw TranscriptionException(diagnosticUrl, status)
        }
    }

    override fun close() = client.close()

    @Serializable
    private data class VerboseResponse(
        val text: String,
        val language: String? = null,
        val duration: Double? = null,
        val segments: List<VerboseSegment>? = null,
    )

    @Serializable
    private data class VerboseSegment(
        val start: Double,
        val end: Double,
        val text: String,
        val compression_ratio: Double? = null,
    )

    private companion object {
        const val MAX_RETRIES = 3

        /** faster-whisper がループ判定に使う値。これより大きいセグメントは繰り返しの幻覚。 */
        const val MAX_COMPRESSION_RATIO = 2.4
        val json = Json { ignoreUnknownKeys = true }
    }
}

class TranscriptionException internal constructor(endpoint: String, val status: Int?) :
    Exception("STT request failed for $endpoint (HTTP status ${status ?: "unavailable"})") {
    internal val retryableHttpStatus: Boolean get() = status == 429 || status in 500..599
    val isConfigurationError: Boolean get() = status in 400..499 && status != 429
}
