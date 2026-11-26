package net.kigawa.vorelis.storage.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ExportKeyTest {
    private val session = UUID.fromString("a73050c7-b630-41da-a997-a9e36ad32153")

    @Test
    fun `canonical export key round trips with unsigned IDs and nested paths`() {
        val key = ExportKey(ULong.MAX_VALUE, 22u, session, "all-speakers/v1_mixed.ogg")
        assertEquals("18446744073709551615/22/$session/exports/all-speakers/v1_mixed.ogg", key.toString())
        assertEquals(key, ExportKey.parse(key.toString()))
        val max = ExportKey(ULong.MAX_VALUE, ULong.MAX_VALUE, session, "a".repeat(ExportKey.MAX_PATH_LENGTH))
        assertEquals(1024, max.toString().encodeToByteArray().size)
        assertEquals(max, ExportKey.parse(max.toString()))
    }

    @Test
    fun `invalid path components and excessive lengths are rejected`() {
        for (path in listOf("", "/mix.ogg", "a/", "a//b", ".", "..", ".a", "a/.b", "a/../b",
            "a b", "a\\b", "a%2fb", "音.ogg", "a".repeat(ExportKey.MAX_PATH_LENGTH + 1))) {
            assertThrows(IllegalArgumentException::class.java, { ExportKey(1u, 2u, session, path) }, path)
            assertThrows(IllegalArgumentException::class.java, { ExportKey.parse("1/2/$session/exports/$path") }, path)
        }
    }

    @Test
    fun `noncanonical export prefixes are rejected`() {
        for (key in listOf(
            "01/2/$session/exports/mixed.ogg",
            "1/+2/$session/exports/mixed.ogg",
            "1/2/${session.toString().uppercase()}/exports/mixed.ogg",
            "1/2/1-1-1-1-1/exports/mixed.ogg",
            "1/2/$session/tracks/mixed.ogg",
        )) {
            assertThrows(IllegalArgumentException::class.java, { ExportKey.parse(key) }, key)
        }
    }
}
