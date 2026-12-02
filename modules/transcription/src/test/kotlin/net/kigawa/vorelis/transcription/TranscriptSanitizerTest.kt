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
}
