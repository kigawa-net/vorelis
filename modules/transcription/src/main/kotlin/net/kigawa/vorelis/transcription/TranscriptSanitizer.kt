package net.kigawa.vorelis.transcription

/**
 * Whisper は無音・雑音・音楽の区間で同じ語を延々と繰り返すことがある
 * （例: 「ううううう…」「いけそうだねいけそうだね…」）。
 * そのまま保存すると議事録まで壊れるため、同じパターンの異常な繰り返しを取り除く。
 *
 * 短い相づちの繰り返し（「はいはいはいはい」など）は消さないよう、
 * 繰り返し全体が [MIN_RUN_CHARS] 文字以上の場合だけ削除する。
 */
object TranscriptSanitizer {
    /** これ以上の回数が続いたら幻覚とみなす。 */
    private const val MIN_REPEATS = 5

    /** 繰り返しの単位として扱う最大文字数。 */
    private const val MAX_PATTERN_CHARS = 24

    /** 削除対象にする繰り返し全体の最小文字数。短い相づちを残すための下限。 */
    private const val MIN_RUN_CHARS = 20

    /** 短い語が数セグメント続いただけでは消さない。 */
    private const val MIN_HALLUCINATION_SEGMENTS = 3

    /** 幻覚として扱うセグメントの最大文字数。 */
    private const val MAX_HALLUCINATION_CHARS = 8

    /** 幻覚の繰り返しとみなす最小の合計時間。 */
    private const val MIN_HALLUCINATION_MILLIS = 30_000L

    /** 1 セグメントがこれ以上長いのに短い語だけなら幻覚とみなす。 */
    private const val LONG_SEGMENT_MILLIS = 20_000L

    // セグメント間は空白や改行で区切られることがあるため、繰り返しの間に \s* を許す。
    private val repeatedRun = Regex("(.{1,$MAX_PATTERN_CHARS}?)(?:\\s*\\1){${MIN_REPEATS - 1},}")
    private val whitespace = Regex("\\s+")

    fun sanitize(text: String): String {
        if (text.length < MIN_RUN_CHARS) return text
        val runs = repeatedRun.findAll(text)
            .filter { it.value.length >= MIN_RUN_CHARS }
            .map { it.range }
            .toList()
        if (runs.isEmpty()) return text
        val builder = StringBuilder(text)
        // 後ろから消せば、前の範囲の開始位置がずれない。
        runs.asReversed().forEach { builder.delete(it.first, it.last + 1) }
        return builder.toString().replace(whitespace, " ").trim()
    }

    /**
     * セグメント単位で現れる幻覚を落とす。
     *
     * Whisper は長い音声で「何」「うん」のような短い語を 30 秒単位のセグメントとして
     * 延々と繰り返すことがある。各セグメントの文字列だけを見ると正常な短文なので
     * [sanitize] では消せない。同じ短い文字列が続き、全体で一定時間以上になる場合だけ
     * 幻覚として扱う。
     */
    fun sanitizeSegments(segments: List<TranscriptionSegment>): List<TranscriptionSegment> {
        if (segments.isEmpty()) return segments
        val kept = ArrayList<TranscriptionSegment>(segments.size)
        var index = 0
        while (index < segments.size) {
            val text = normalize(segments[index].text)
            var end = index + 1
            while (end < segments.size && normalize(segments[end].text) == text) end++
            val run = segments.subList(index, end)
            val duration = run.last().endMillis - run.first().startMillis
            val hallucination = text.isNotEmpty() && text.length <= MAX_HALLUCINATION_CHARS &&
                run.size >= MIN_HALLUCINATION_SEGMENTS && duration >= MIN_HALLUCINATION_MILLIS
            if (!hallucination) kept.addAll(run)
            index = end
        }
        return kept.filterNot {
            it.endMillis - it.startMillis >= LONG_SEGMENT_MILLIS &&
                normalize(it.text).length <= MAX_HALLUCINATION_CHARS
        }
    }

    private fun normalize(text: String): String = text.replace(whitespace, "").trim()
}
