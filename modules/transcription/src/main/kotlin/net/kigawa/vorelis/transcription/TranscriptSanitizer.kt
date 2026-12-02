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

    private val repeatedRun = Regex("(.{1,$MAX_PATTERN_CHARS}?)\\1{${MIN_REPEATS - 1},}")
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
}
