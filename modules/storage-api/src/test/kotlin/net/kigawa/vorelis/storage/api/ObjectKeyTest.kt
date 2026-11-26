package net.kigawa.vorelis.storage.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

class ObjectKeyTest {
    private val session = UUID.fromString("a73050c7-b630-41da-a997-a9e36ad32153")

    @Test
    fun `canonical object key round trips with unsigned IDs`() {
        val key = ObjectKey(ULong.MAX_VALUE, 22u, session, 44u, 1)
        assertEquals("18446744073709551615/22/$session/tracks/44/000001.opuspack", key.toString())
        assertEquals(key, ObjectKey.parse(key.toString()))
        val maxSegment = "18446744073709551615/22/$session/tracks/44/2147483647.opuspack"
        assertEquals(maxSegment, key.copy(segment = Int.MAX_VALUE).toString())
        assertEquals(key.copy(segment = Int.MAX_VALUE), ObjectKey.parse(maxSegment))
    }

    @Test
    fun `malformed and noncanonical keys are rejected`() {
        val valid = "1/22/$session/tracks/44/000001.opuspack"
        for (invalid in listOf(
            "/$valid",
            "../$valid",
            valid.replace("/22/", "/../"),
            valid.replace("/22/", "/./"),
            valid.replace("/22/", "//22/"),
            valid.replace("/22/", "/022/"),
            valid.replace("/22/", "/-22/"),
            valid.replace("/22/", "/18446744073709551616/"),
            valid.replace("/22/", "/+22/"),
            valid.replace(session.toString(), "invalid-uuid"),
            valid.replace(session.toString(), session.toString().uppercase()),
            valid.replace("/tracks/", "/track/"),
            valid.replace("000001", "1"),
            valid.replace("000001", "000000"),
            valid.replace("000001", "0000001"),
            valid.replace("000001", "2147483648"),
            valid.replace(".opuspack", ".ogg"),
            valid.replace('/', '\\'),
            "$valid.tmp",
            "$valid/",
        )) {
            assertThrows(IllegalArgumentException::class.java, { ObjectKey.parse(invalid) }, invalid)
        }
    }

    @Test
    fun `constructor enforces the segment range`() {
        for (segment in listOf(-1, 0)) {
            assertThrows(IllegalArgumentException::class.java) { ObjectKey(1u, 2u, session, 3u, segment) }
        }
    }
}
