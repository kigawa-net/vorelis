package net.kigawa.vorelis.summarization

import kotlinx.coroutines.runBlocking
import net.kigawa.vorelis.transcription.TranscriptionSegment
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SummaryGeneratorTest {
    @Test
    fun `asks for grounded Japanese minutes and sends full text and timestamps within bounds`() = runBlocking {
        val expected = SummaryResult("## 決定事項\n- 来週に延期", "llm")
        val generator = SummaryGenerator(ChatClient { system, user ->
            listOf("Markdown", "概要", "話題と要点", "決定事項", "未決事項", "次アクション", "箇条書き", "「推測」", "原文")
                .forEach { assertTrue(it in system, "Missing instruction for $it") }
            assertTrue("来週に延期" in user)
            assertTrue("[125–2080 ms] 来週に延期" in user)
            assertFalse("中間を省略しました" in user)
            expected
        })
        assertEquals(expected, generator.generate("来週に延期", listOf(TranscriptionSegment(125, 2080, "来週に延期"))))
    }

    @Test
    fun `retains the default budget across the head and tail without splitting Unicode code points`() = runBlocking {
        val head = "a".repeat(29_999) + "🙂"
        val tail = "🙃" + "z".repeat(29_999)
        val generator = SummaryGenerator(ChatClient { _, user ->
            val excerpt = user.substringAfter('\n').trimEnd()
            assertTrue(excerpt.startsWith("$head\n"))
            assertTrue(excerpt.endsWith("\n$tail"))
            assertTrue("本文の中間を省略しました" in excerpt)
            assertFalse("omitted middle" in excerpt)
            SummaryResult("minutes", "llm")
        })
        generator.generate(head + "omitted middle" + tail, emptyList())
        Unit
    }

    @Test
    fun `keeps head and tail segments with a count cap and notes omitted evidence`() = runBlocking {
        val generator = SummaryGenerator(ChatClient { _, user ->
            val lines = user.lineSequence().filter { it.startsWith("[") }.toList()
            assertEquals(listOf("[0–1 ms] cue 0", "[10–11 ms] cue 1", "[60–61 ms] cue 6"), lines)
            assertTrue("一部の時刻付きセグメントを省略しました" in user)
            SummaryResult("minutes", "llm")
        }, maxSegments = 3)
        generator.generate("body", (0L..6L).map { TranscriptionSegment(it * 10, it * 10 + 1, "cue $it") })
        Unit
    }

    @Test
    fun `bounds segment characters even when the segment count fits`() = runBlocking {
        val large = "large".repeat(10_000)
        val generator = SummaryGenerator(ChatClient { _, user ->
            assertTrue("[0–1 ms] start" in user)
            assertTrue("[2–3 ms] end" in user)
            assertFalse(large.take(100) in user)
            assertTrue("一部の時刻付きセグメントを省略しました" in user)
            SummaryResult("minutes", "llm")
        }, maxInputChars = 200)
        generator.generate("body", listOf(
            TranscriptionSegment(0, 1, "start"), TranscriptionSegment(1, 2, large), TranscriptionSegment(2, 3, "end"),
        ))
        Unit
    }

    @Test
    fun `sends text chat with offsets and authors alongside the transcript`() = runBlocking {
        val generator = SummaryGenerator(ChatClient { _, user ->
            assertTrue("【テキストチャット" in user)
            assertTrue("[61000 ms] たなか: 資料を貼ります" in user)
            assertTrue("[62000 ms] ユーザー 401: 確認しました" in user)
            SummaryResult("minutes", "llm")
        })
        generator.generate(
            "来週に延期",
            listOf(TranscriptionSegment(125, 2080, "来週に延期")),
            listOf(ChatLog(61_000, "たなか", "資料を貼ります"), ChatLog(62_000, "ユーザー 401", "確認しました")),
        )
        Unit
    }

    @Test
    fun `omits the chat section when no chat was posted`() = runBlocking {
        val generator = SummaryGenerator(ChatClient { _, user ->
            assertFalse("テキストチャット" in user)
            SummaryResult("minutes", "llm")
        })
        generator.generate("来週に延期", emptyList(), emptyList())
        Unit
    }

    @Test
    fun `notes omitted chat when the chat budget is exceeded`() = runBlocking {
        val generator = SummaryGenerator(ChatClient { _, user ->
            assertTrue("[0 ms] a0:" in user)
            assertTrue("一部のテキストチャットを省略しました" in user)
            SummaryResult("minutes", "llm")
        }, maxInputChars = 200)
        generator.generate("body", emptyList(), (0L..9L).map { ChatLog(it, "a$it", "x".repeat(10)) })
        Unit
    }
}
