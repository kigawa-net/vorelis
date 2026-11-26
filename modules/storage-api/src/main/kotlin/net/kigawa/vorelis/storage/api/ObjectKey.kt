package net.kigawa.vorelis.storage.api

import java.util.UUID

data class ObjectKey(
    val guildId: ULong,
    val channelId: ULong,
    val sessionId: UUID,
    val userId: ULong,
    val segment: Int,
) {
    init {
        require(segment > 0) { "Segment must be positive" }
    }

    override fun toString(): String =
        "$guildId/$channelId/$sessionId/tracks/$userId/${segment.toString().padStart(6, '0')}.opuspack"

    companion object {
        fun parse(value: String): ObjectKey {
            val parts = value.split('/', limit = 7)
            require(parts.size == 6 && parts[3] == "tracks" && parts[5].endsWith(".opuspack")) {
                "Invalid object key layout"
            }
            val key = ObjectKey(
                parts[0].toULong(),
                parts[1].toULong(),
                UUID.fromString(parts[2]),
                parts[4].toULong(),
                parts[5].removeSuffix(".opuspack").toInt(),
            )
            require(key.toString() == value) { "Object key must use canonical formatting" }
            return key
        }
    }
}
