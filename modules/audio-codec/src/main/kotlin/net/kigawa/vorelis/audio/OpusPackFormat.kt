package net.kigawa.vorelis.audio

object OpusPackFormat {
    const val MAGIC = 0x564f504b // VOPK
    const val VERSION = 0
    const val FILE_HEADER_BYTES = Int.SIZE_BYTES + 1
    const val RECORD_HEADER_BYTES = 36
    const val CRC_BYTES = Int.SIZE_BYTES
    const val RECORD_OVERHEAD_BYTES = RECORD_HEADER_BYTES + CRC_BYTES
    const val MAX_PAYLOAD_BYTES = 0xffff
}
