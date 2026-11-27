package net.kigawa.vorelis.transcription

fun interface Transcriber {
    suspend fun transcribe(audio: ByteArray, filename: String, language: String?): TranscriptionResult
}

data class TranscriptionResult(
    val text: String,
    val language: String?,
    val durationSeconds: Double?,
    val segments: List<TranscriptionSegment>,
)

data class TranscriptionSegment(val startMillis: Long, val endMillis: Long, val text: String)
