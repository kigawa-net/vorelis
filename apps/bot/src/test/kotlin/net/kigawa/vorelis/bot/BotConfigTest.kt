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
}
