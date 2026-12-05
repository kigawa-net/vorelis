package net.kigawa.vorelis.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class SessionTokensTest {
    private val secret = ByteArray(32) { it.toByte() }
    private val now = Instant.parse("2026-01-01T00:00:00Z")
    private val tokens = SessionTokens(secret, Clock.fixed(now, ZoneOffset.UTC))

    @Test
    fun `manage guilds are limited to member guilds and capped`() {
        val members = (1..80).map { "g%03d".format(it) }.toSet()
        val claims = checkNotNull(tokens.verify(tokens.issue("42", members, members + "outsider")))
        assertEquals(SessionTokens.MAX_MANAGE_GUILDS, claims.manageGuildIds.size)
        assertTrue(claims.manageGuildIds.all { it in members })
        assertEquals(emptySet<String>(), checkNotNull(tokens.verify(tokens.issue("42", members))).manageGuildIds)
    }

    @Test
    fun `discord guild manage permission is derived from the bitfield`() {
        assertTrue(DiscordGuild("1", "32").canManage)
        assertTrue(DiscordGuild("1", "8").canManage)
        assertTrue(DiscordGuild("1", "1099511627775").canManage)
        assertEquals(false, DiscordGuild("1", "2147483648").canManage) // 0x80000000 only
        assertEquals(false, DiscordGuild("1", "0").canManage)
        assertEquals(false, DiscordGuild("1", "garbage").canManage)
        assertEquals(false, DiscordGuild("1").canManage)
    }

    @Test
    fun `discord guild ids are kept so membership can be resolved per request`() {
        val discord = setOf("101", "102", "103")
        val claims = checkNotNull(tokens.verify(tokens.issue(
            "42",
            discordGuildIds = discord,
            manageDiscordGuildIds = setOf("102", "999"),
        )))
        assertEquals(discord, claims.discordGuildIds)
        assertEquals(setOf("102"), claims.manageDiscordGuildIds)
        assertEquals(emptySet<String>(), claims.guildIds)
    }

    @Test
    fun `signed session round trips and has a fresh nonce`() {
        val guilds = setOf("guild-a", "guild-b")
        val first = checkNotNull(tokens.verify(tokens.issue("42", guilds)))
        val second = checkNotNull(tokens.verify(tokens.issue("42", guilds)))
        assertEquals("42", first.userId)
        assertEquals(guilds, first.guildIds)
        assertEquals(now.plus(tokens.lifetime).epochSecond, first.expiresAtEpochSeconds)
        assertNotEquals(first.nonce, second.nonce)
    }

    @Test
    fun `modified payload or signature and a different key are rejected`() {
        val (payload, signature) = tokens.issue("42", emptySet()).split('.')
        assertNull(tokens.verify("${mutate(payload)}.$signature"))
        assertNull(tokens.verify("$payload.${mutate(signature)}"))
        assertNull(SessionTokens(ByteArray(32)).verify("$payload.$signature"))
    }

    @Test
    fun `session expires at the expiration second`() {
        val expired = SessionTokens(secret, Clock.fixed(now.plus(tokens.lifetime), ZoneOffset.UTC))
        assertNull(expired.verify(tokens.issue("42", emptySet())))
    }

    @Test
    fun `base64url is canonical and unknown formats are rejected`() {
        val token = tokens.issue("42", emptySet())
        val (payload, signature) = token.split('.')
        assertTrue(Regex("[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]{43}").matches(token))
        assertEquals(32, Base64.getUrlDecoder().decode(signature).size)
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val alternateSignature = signature.dropLast(1) + alphabet[alphabet.indexOf(signature.last()) + 1]
        for (invalid in listOf("", "$token.extra", "$token=", "$payload.+$signature", "$payload.$alternateSignature")) {
            assertNull(tokens.verify(invalid))
        }
        assertThrows(IllegalArgumentException::class.java) { SessionTokens(ByteArray(31)) }
    }
}

internal fun mutate(value: String): String = (if (value.first() == 'A') "B" else "A") + value.drop(1)
