package net.kigawa.vorelis.spike

internal data class RecordedPacket(
    val userId: Long,
    val ssrc: Int,
    val sequence: Int,
    val rtpTimestamp: Int,
    val sessionMillis: Long,
    val receivedAtNanos: Long,
    val payload: ByteArray,
)
