package net.kigawa.vorelis.audio

data class RecordedPacket(
    val userId: Long,
    val ssrc: Int,
    val sequence: Int,
    val rtpTimestamp: Int,
    val sessionMillis: Long,
    val receivedAtNanos: Long,
    val payload: ByteArray,
)
