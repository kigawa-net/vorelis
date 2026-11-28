package net.kigawa.vorelis.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.http.headersOf
import io.ktor.http.parseQueryString
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DiscordHttpOAuthClientTest {
    @Test
    fun `authorization code exchange and identity requests use the expected Discord endpoints`() = runBlocking {
        val paths = mutableListOf<String>()
        val callback = "https://api.example.test/api/v1/auth/discord/callback"
        val engine = MockEngine { request ->
            assertEquals("https", request.url.protocol.name)
            assertEquals("discord.com", request.url.host)
            val path = request.url.encodedPath
            paths += path
            val body = when (path) {
                "/api/oauth2/token" -> {
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(ContentType.Application.FormUrlEncoded, request.body.contentType?.withoutParameters())
                    val form = parseQueryString((request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString())
                    assertEquals("client", form["client_id"])
                    assertEquals("secret", form["client_secret"])
                    assertEquals("authorization_code", form["grant_type"])
                    assertEquals("test+code", form["code"])
                    assertEquals(callback, form["redirect_uri"])
                    assertEquals("verifier", form["code_verifier"])
                    """{"access_token":"discord-token","token_type":"Bearer","expires_in":60}"""
                }
                "/api/users/@me", "/api/users/@me/guilds" -> {
                    assertEquals(HttpMethod.Get, request.method)
                    assertEquals("Bearer discord-token", request.headers[HttpHeaders.Authorization])
                    if (path.endsWith("/guilds")) """[{"id":"43","name":"Guild","permissions":"32"}]"""
                    else """{"id":"42","username":"User"}"""
                }
                else -> error("Unexpected path")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        HttpClient(engine).use { http ->
            val oauth = DiscordHttpOAuthClient(http, "client", "secret")
            val token = oauth.exchange("test+code", callback, "verifier")
            assertEquals(DiscordUser("42"), oauth.currentUser(token.accessToken))
            assertEquals(listOf(DiscordGuild("43", "32")), oauth.userGuilds(token.accessToken))
        }
        assertEquals(listOf("/api/oauth2/token", "/api/users/@me", "/api/users/@me/guilds"), paths)
    }
}
