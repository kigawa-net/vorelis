package net.kigawa.vorelis.persistence

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DatabaseConfigTest {
    @Test
    fun `connection pools are capped well below the shared per-user limit`() {
        val config = DatabaseConfig.fromEnvironment(
            mapOf(
                "VORELIS_DB_HOST" to "db.example.test",
                "VORELIS_DB_NAME" to "vorelis",
                "VORELIS_DB_USER" to "vorelis",
                "VORELIS_DB_PASSWORD" to "secret",
            ),
        )
        // api x2 + worker + bot share one DB user: 4 pods x max must stay under its cap.
        val hikari = config.hikariConfig()
        assertEquals(5, hikari.maximumPoolSize)
        assertEquals(2, hikari.minimumIdle)
        // Failover 後に旧 primary へ張り付いた接続を速やかに捨てる。
        assertEquals(60_000, hikari.maxLifetime)
    }

    @Test
    fun `pool sizes are tunable and invalid values fall back to the caps`() {
        val config = DatabaseConfig.fromEnvironment(
            mapOf(
                "VORELIS_DB_HOST" to "db.example.test",
                "VORELIS_DB_NAME" to "vorelis",
                "VORELIS_DB_USER" to "vorelis",
                "VORELIS_DB_PASSWORD" to "secret",
                "VORELIS_DB_MAX_POOL_SIZE" to "3",
                "VORELIS_DB_MIN_IDLE" to "1",
            ),
        )
        val tuned = config.hikariConfig()
        assertEquals(3, tuned.maximumPoolSize)
        assertEquals(1, tuned.minimumIdle)

        val fallback = DatabaseConfig.fromEnvironment(
            mapOf(
                "VORELIS_DB_HOST" to "db.example.test",
                "VORELIS_DB_NAME" to "vorelis",
                "VORELIS_DB_USER" to "vorelis",
                "VORELIS_DB_PASSWORD" to "secret",
                "VORELIS_DB_MAX_POOL_SIZE" to "huge",
                "VORELIS_DB_MIN_IDLE" to "0",
            ),
        ).hikariConfig()
        assertEquals(5, fallback.maximumPoolSize)
        assertEquals(2, fallback.minimumIdle)
    }
}
