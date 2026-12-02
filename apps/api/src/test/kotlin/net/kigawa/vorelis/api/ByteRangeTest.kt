package net.kigawa.vorelis.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByteRangeTest {
    @Test
    fun `parses closed, open ended and suffix ranges`() {
        assertEquals(ByteRange(1, 3), parseByteRange("bytes=1-3", 5))
        assertEquals(ByteRange(2, 4), parseByteRange("bytes=2-", 5))
        assertEquals(ByteRange(3, 4), parseByteRange("bytes=-2", 5))
        assertEquals(ByteRange(0, 4), parseByteRange("bytes=0-999", 5))
        assertEquals(ByteRange(0, 4), parseByteRange("bytes=-999", 5))
        assertEquals(ByteRange(0, 4), parseByteRange("BYTES=0-4", 5))
        assertEquals(ByteRange(4, 4), parseByteRange("bytes=4-4", 5))
    }

    @Test
    fun `rejects malformed, multi range and unsatisfiable requests`() {
        assertNull(parseByteRange("items=0-1", 5))
        assertNull(parseByteRange("bytes=0-1,3-4", 5))
        assertNull(parseByteRange("bytes=abc", 5))
        assertNull(parseByteRange("bytes=-", 5))
        assertNull(parseByteRange("bytes=-0", 5))
        assertNull(parseByteRange("bytes=5-", 5))
        assertNull(parseByteRange("bytes=3-1", 5))
        assertNull(parseByteRange("bytes=0-1", 0))
    }
}
