package net.kigawa.vorelis.summarization

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

class OpenAiCompatibleChatClient internal constructor(
    private val config: LlmConfig,
    engine: HttpClientEngineFactory<*>,
    private val backoff: suspend (Long) -> Unit = { delay(it) },
) : ChatClient, AutoCloseable {
    constructor(config: LlmConfig) : this(config, CIO)

    private val endpoint = "${config.baseUrl.trimEnd('/')}/chat/completions"
    private val client = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
        install(HttpTimeout) {
            requestTimeoutMillis = config.timeout.toMillis()
            connectTimeoutMillis = config.timeout.toMillis()
            socketTimeoutMillis = config.timeout.toMillis()
        }
    }

    override suspend fun complete(system: String, user: String): SummaryResult {
        // 4096: enable_thinking=false でも難しい録音ではモデルが reasoning を
        // 生成するので、2048 だと思考のみで消費され content が空になる
        // (finish_reason=length で失敗。2026-12-18 の切り分けで判明)。
        val request = ChatRequest(config.model, 0.2, 4096, listOf(Message("system", system), Message("user", user)))
        repeat(3) { attempt ->
            try {
                return send(request)
            } catch (failure: ChatException) {
                if (!failure.retryableHttpStatus) throw failure
                backoff(250L shl attempt)
            }
        }
        return send(request)
    }

    private suspend fun send(request: ChatRequest): SummaryResult {
        var status: Int? = null
        try {
            return client.preparePost(endpoint) {
                config.apiKey?.takeIf(String::isNotBlank)?.let { bearerAuth(it) }
                contentType(ContentType.Application.Json)
                setBody(json.encodeToString(request))
            }.execute { response ->
                status = response.status.value
                if (response.status.value !in 200..299) throw ChatException(status)
                val body = json.decodeFromString<ChatResponse>(response.bodyAsText())
                val choice = body.choices.firstOrNull()
                val markdown = choice?.message?.content?.trim()
                // 200 でも content が空のことがある(qwen4 thinking 残存・上流異常)。
                // 原文や応答本文は載せず、構造だけを例外メッセージに出す。
                if (markdown.isNullOrEmpty()) {
                    throw ChatException(
                        status,
                        "empty content (choices=${body.choices.size}, finishReason=${choice?.finishReason})",
                    )
                }
                SummaryResult(markdown, body.model?.takeIf(String::isNotBlank) ?: config.model)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ChatException) {
            throw failure
        } catch (_: Exception) {
            // Request and decoder exceptions can contain credentials or excerpts of the input and response.
            throw ChatException(status)
        }
    }

    override fun close() = client.close()

    @Serializable
    private data class ChatRequest(
        val model: String,
        val temperature: Double,
        @SerialName("max_tokens") val maxTokens: Int,
        val messages: List<Message>,
        // 上流(qwen4 via llama-server --jinja)は thinking モデル。max_tokens を
        // reasoning で消費しきって content が空になり、HTTP 200 のまま失敗する
        // (2026-12-17 の GENERATE_SUMMARY 大量失敗)。要約では thinking を無効化する。
        @SerialName("chat_template_kwargs") val chatTemplateKwargs: ChatTemplateKwargs = ChatTemplateKwargs(),
    )

    @Serializable
    private data class ChatTemplateKwargs(
        @SerialName("enable_thinking") val enableThinking: Boolean = false,
    )

    @Serializable
    private data class Message(val role: String, val content: String)

    @Serializable
    private data class ChatResponse(val choices: List<Choice>, val model: String? = null)

    @Serializable
    private data class Choice(val message: Completion, @SerialName("finish_reason") val finishReason: String? = null)

    @Serializable
    private data class Completion(val content: String? = null)

    private companion object {
        // encodeDefaults = true が無いと、既定値と同じ chat_template_kwargs が
        // リクエストから丸ごと省略され、上流の thinking 無効化が効かない。
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}

class ChatException(val status: Int?, detail: String? = null) :
    Exception("LLM request failed (HTTP status ${status ?: "unavailable"}${detail?.let { ", $it" } ?: ""})") {
    internal val retryableHttpStatus: Boolean get() = status == 429 || status in 500..599
    val isConfigurationError: Boolean get() = status in 400..499 && status != 429
}
