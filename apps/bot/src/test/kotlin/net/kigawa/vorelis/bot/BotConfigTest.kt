package net.kigawa.vorelis.bot

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BotConfigTest {
    private val base = mapOf(
        "VORELIS_TOKEN" to "t", "VORELIS_GUILD_ID" to "1", "VORELIS_CHANNEL_ID" to "2",
        "VORELIS_DB_NAME" to "db", "VORELIS_DB_USER" to "u", "VORELIS_DB_PASSWORD" to "p",
    )

    @Test
    fun `auto start is off by default and only true enables it`() {
        assertEquals(false, BotConfig.fromEnvironment(base).autoStart)
        assertEquals(false, BotConfig.fromEnvironment(base + ("VORELIS_AUTO_START" to "false")).autoStart)
        assertEquals(true, BotConfig.fromEnvironment(base + ("VORELIS_AUTO_START" to "true")).autoStart)
        assertThrows<IllegalArgumentException> { BotConfig.fromEnvironment(base + ("VORELIS_AUTO_START" to "yes")) }
    }

    @Test
    fun `message content intent is off by default and only true enables it`() {
        assertEquals(false, BotConfig.fromEnvironment(base).messageContentIntent)
        assertEquals(false, BotConfig.fromEnvironment(base + ("VORELIS_MESSAGE_CONTENT_INTENT" to "false")).messageContentIntent)
        assertEquals(true, BotConfig.fromEnvironment(base + ("VORELIS_MESSAGE_CONTENT_INTENT" to "true")).messageContentIntent)
        assertThrows<IllegalArgumentException> {
            BotConfig.fromEnvironment(base + ("VORELIS_MESSAGE_CONTENT_INTENT" to "yes"))
        }
    }

    @Test
    fun `consent is required by default and can default to granted`() {
        assertEquals(false, BotConfig.fromEnvironment(base).consentDefaultGranted)
        assertEquals(false, BotConfig.fromEnvironment(base + ("VORELIS_CONSENT_DEFAULT" to "required")).consentDefaultGranted)
        assertEquals(true, BotConfig.fromEnvironment(base + ("VORELIS_CONSENT_DEFAULT" to "granted")).consentDefaultGranted)
        assertThrows<IllegalArgumentException> {
            BotConfig.fromEnvironment(base + ("VORELIS_CONSENT_DEFAULT" to "yes"))
        }
    }

    @Test
    fun `instance id and lease ttl have defaults and are validated`() {
        val defaults = BotConfig.fromEnvironment(base)
        assertEquals(30L, defaults.leaseTtlSeconds)
        assertEquals(true, defaults.instanceId.isNotBlank())
        val set = BotConfig.fromEnvironment(base + ("VORELIS_INSTANCE_ID" to " bot-a ") + ("VORELIS_LEASE_TTL_SECONDS" to "60"))
        assertEquals("bot-a", set.instanceId)
        assertEquals(60L, set.leaseTtlSeconds)
        assertThrows<IllegalArgumentException> { BotConfig.fromEnvironment(base + ("VORELIS_LEASE_TTL_SECONDS" to "1")) }
        assertThrows<IllegalArgumentException> { BotConfig.fromEnvironment(base + ("VORELIS_INSTANCE_ID" to " ")) }
    }
}
