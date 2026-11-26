package net.kigawa.vorelis.auth

import io.ktor.http.Url
import io.ktor.http.encodedPath
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class DiscordAuthorizationTest {
    private val secret = ByteArray(32)
    private val callback = "https://api.example.test/api/v1/auth/discord/callback"
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val authorization = DiscordAuthorization(secret, "client", callback, clock)

    @Test
    fun `state round trips with matching browser verifier and authorization URL uses S256`() {
        val request = authorization.start("/return?from=discord")
        val url = Url(request.url)
        val state = checkNotNull(url.parameters["state"])
        val hash = MessageDigest.getInstance("SHA-256").digest(request.verifier.encodeToByteArray())
        assertEquals("discord.com", url.host)
        assertEquals("/oauth2/authorize", url.encodedPath)
        assertEquals("code", url.parameters["response_type"])
        assertEquals("client", url.parameters["client_id"])
        assertEquals(callback, url.parameters["redirect_uri"])
        assertEquals("identify guilds", url.parameters["scope"])
        assertEquals("S256", url.parameters["code_challenge_method"])
        assertEquals(Base64.getUrlEncoder().withoutPadding().encodeToString(hash), url.parameters["code_challenge"])
        assertEquals("/return?from=discord", authorization.verify(state, request.verifier))
        assertNotEquals(request.verifier, authorization.start("/return").verifier)
    }

    @Test
    fun `state rejects tampering wrong verifier expiration and session tokens`() {
        val request = authorization.start("/")
        val state = checkNotNull(Url(request.url).parameters["state"])
        assertNull(authorization.verify(mutate(state), request.verifier))
        assertNull(authorization.verify(state, authorization.start("/").verifier))
        val expired = DiscordAuthorization(secret, "client", callback, Clock.fixed(now.plus(authorization.lifetime), ZoneOffset.UTC))
        assertNull(expired.verify(state, request.verifier))
        val tokens = SessionTokens(secret, clock)
        assertNull(authorization.verify(tokens.issue("42", emptySet()), request.verifier))
        assertNull(tokens.verify(state))
    }
}
