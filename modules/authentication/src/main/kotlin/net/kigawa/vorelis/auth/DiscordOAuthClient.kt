package net.kigawa.vorelis.auth

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.http.parameters
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

interface DiscordOAuthClient {
    suspend fun exchange(code: String, redirectUri: String): DiscordTokens = exchange(code, redirectUri, null)
    suspend fun exchange(code: String, redirectUri: String, codeVerifier: String?): DiscordTokens
    suspend fun currentUser(accessToken: String): DiscordUser
    suspend fun userGuilds(accessToken: String): List<DiscordGuild>
}

@Serializable
class DiscordTokens(@SerialName("access_token") val accessToken: String)

@Serializable
data class DiscordUser(val id: String)

@Serializable
data class DiscordGuild(
    val id: String,
    // Discord は permissions を文字列で返すが、数値で返す場合もある（2026-12-01 に数値で返り、
    // 文字列としてデコードできずログインが失敗した）。どちらでも受ける。
    @Serializable(with = FlexibleStringSerializer::class) val permissions: String = "0",
) {
    /** True when the user holds ADMINISTRATOR or MANAGE_GUILD in this guild (Discord sends the bitfield as a string). */
    val canManage: Boolean
        get() = (permissions.toULongOrNull() ?: 0uL) and MANAGE_MASK != 0uL
}

private const val MANAGE_MASK = 0x28uL // ADMINISTRATOR (0x8) | MANAGE_GUILD (0x20)

internal object FlexibleStringSerializer : kotlinx.serialization.KSerializer<String> {
    override val descriptor = kotlinx.serialization.descriptors.PrimitiveSerialDescriptor(
        "FlexibleString", kotlinx.serialization.descriptors.PrimitiveKind.STRING,
    )

    override fun deserialize(decoder: kotlinx.serialization.encoding.Decoder): String =
        (decoder as kotlinx.serialization.json.JsonDecoder).decodeJsonElement().jsonPrimitive.content

    override fun serialize(encoder: kotlinx.serialization.encoding.Encoder, value: String) =
        encoder.encodeString(value)
}
private val log = LoggerFactory.getLogger(DiscordHttpOAuthClient::class.java)

class DiscordHttpOAuthClient(
    private val http: HttpClient,
    private val clientId: String,
    private val clientSecret: String,
) : DiscordOAuthClient {
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun exchange(code: String, redirectUri: String, codeVerifier: String?): DiscordTokens =
        decode(http.submitForm("$API/oauth2/token", parameters {
            append("client_id", clientId)
            append("client_secret", clientSecret)
            append("grant_type", "authorization_code")
            append("code", code)
            append("redirect_uri", redirectUri)
            codeVerifier?.let { append("code_verifier", it) }
        }))

    override suspend fun currentUser(accessToken: String): DiscordUser =
        decode(http.get("$API/users/@me") { bearerAuth(accessToken) })

    override suspend fun userGuilds(accessToken: String): List<DiscordGuild> =
        decode(http.get("$API/users/@me/guilds") { bearerAuth(accessToken) })

    private suspend inline fun <reified T> decode(response: HttpResponse): T {
        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            // error / error_description のみ。トークンは含まれない。原因の切り分けに必要。
            log.warn("Discord OAuth request failed: status={} body={}", response.status.value, body.take(300))
            throw IllegalStateException("Discord OAuth request failed (${response.status.value})")
        }
        return json.decodeFromString(body)
    }

    private companion object {
        const val API = "https://discord.com/api"
    }
}
