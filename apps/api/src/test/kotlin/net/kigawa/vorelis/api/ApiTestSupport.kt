package net.kigawa.vorelis.api

import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import net.kigawa.vorelis.auth.DiscordGuild
import net.kigawa.vorelis.auth.DiscordOAuthClient
import net.kigawa.vorelis.auth.DiscordTokens
import net.kigawa.vorelis.auth.DiscordUser
import org.junit.jupiter.api.Assertions.assertEquals

internal class FakeDiscordOAuth : DiscordOAuthClient {
    var exchangeCount = 0
        private set
    var verifier: String? = null
        private set

    override suspend fun exchange(code: String, redirectUri: String, codeVerifier: String?): DiscordTokens {
        exchangeCount++
        require(code == "test-code" && redirectUri == testWeb.callbackUri)
        verifier = checkNotNull(codeVerifier)
        return DiscordTokens("fake-discord-token")
    }

    override suspend fun currentUser(accessToken: String): DiscordUser {
        require(accessToken == "fake-discord-token")
        return DiscordUser("42")
    }

    override suspend fun userGuilds(accessToken: String): List<DiscordGuild> {
        require(accessToken == "fake-discord-token")
        return guilds
    }

    /** Guilds the Discord API reports for the user; tests can replace this to exercise large memberships. */
    var guilds: List<DiscordGuild> = listOf(DiscordGuild("101", "32"), DiscordGuild("999", "0"))
}

internal val testWeb = WebConfig("https://api.example.test", secureCookies = true)
internal fun testSecret() = ByteArray(32) { it.toByte() }

internal suspend inline fun <reified T> HttpResponse.json(): T = Json.decodeFromString(bodyAsText())

internal suspend fun assertError(response: HttpResponse, status: HttpStatusCode, code: String) {
    assertEquals(status, response.status)
    val error = response.json<ErrorResponse>().error
    assertEquals(code, error.code)
}
