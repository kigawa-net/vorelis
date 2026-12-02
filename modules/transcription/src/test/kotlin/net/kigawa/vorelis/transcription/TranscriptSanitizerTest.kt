package net.kigawa.vorelis.transcription

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TranscriptSanitizerTest {
    @Test
    fun `removes a long run of one character`() {
        val text = "いけそうだね" + "う".repeat(120)
        assertEquals("いけそうだね", TranscriptSanitizer.sanitize(text))
    }

    @Test
    fun `removes a repeated phrase`() {
        val text = "前置き" + "いけそうだね".repeat(6) + "終わり"
        assertEquals("前置き終わり", TranscriptSanitizer.sanitize(text))
    }

    @Test
    fun `keeps ordinary text`() {
        val text = "さっきがやってるんだけどコストが死んでますバッドゲートへ何コメント?"
        assertEquals(text, TranscriptSanitizer.sanitize(text))
    }

    @Test
    fun `keeps short agreement repeated a few times`() {
        val text = "はいはいはいはい"
        assertEquals(text, TranscriptSanitizer.sanitize(text))
    }

    @Test
    fun `returns blank when the whole text is a hallucination loop`() {
        assertEquals("", TranscriptSanitizer.sanitize("う".repeat(200)))
    }

    @Test
    fun `removes a repetition split across lines`() {
        assertEquals("前置き 終わり", TranscriptSanitizer.sanitize("前置き" + "いけそうだね\n".repeat(5) + "終わり"))
    }

    @Test
    fun `removes a long run of short segments`() {
        val segments = (0 until 10).map {
            TranscriptionSegment(it * 30_000L, (it + 1) * 30_000L, "何")
        }

        assertEquals(emptyList<TranscriptionSegment>(), TranscriptSanitizer.sanitizeSegments(segments))
    }

    @Test
    fun `keeps ordinary segments and short repeated agreements`() {
        val segments = listOf(
            TranscriptionSegment(0, 2_000, "はい"),
            TranscriptionSegment(2_000, 4_000, "はい"),
            TranscriptionSegment(4_000, 6_000, "そうですね"),
            TranscriptionSegment(6_000, 8_000, "はい"),
        )

        assertEquals(segments, TranscriptSanitizer.sanitizeSegments(segments))
    }

    @Test
    fun `drops a long short segment even when there are only two segments`() {
        val segments = listOf(
            TranscriptionSegment(0, 30_000, "何"),
            TranscriptionSegment(30_000, 32_000, "終わります"),
        )

        assertEquals(listOf(segments[1]), TranscriptSanitizer.sanitizeSegments(segments))
    }

    @Test
    fun `drops a single long segment containing only a short word`() {
        val segments = listOf(
            TranscriptionSegment(0, 1_000, "始めます"),
            TranscriptionSegment(1_000, 31_000, "何"),
            TranscriptionSegment(31_000, 33_000, "終わります"),
        )

        assertEquals(
            listOf(segments[0], segments[2]),
            TranscriptSanitizer.sanitizeSegments(segments),
        )
    }
}
