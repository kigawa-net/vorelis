package net.kigawa.vorelis.storage.api

import java.util.UUID

data class ExportKey(
    val guildId: ULong,
    val channelId: ULong,
    val sessionId: UUID,
    val path: String,
) {
    init {
        require(path.length in 1..MAX_PATH_LENGTH && path.split('/').all(PATH_COMPONENT::matches)) { "Invalid export path" }
    }

    override fun toString(): String = "$guildId/$channelId/$sessionId/exports/$path"

    companion object {
        // The longest possible prefix is 87 ASCII bytes. S3 keys may contain up to 1024 bytes.
        const val MAX_PATH_LENGTH = 937
        private val PATH_COMPONENT = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*")

        fun parse(value: String): ExportKey {
            val parts = value.split('/', limit = 5)
            require(parts.size == 5 && parts[3] == "exports") { "Invalid export key layout" }
            val key = ExportKey(parts[0].toULong(), parts[1].toULong(), UUID.fromString(parts[2]), parts[4])
            require(key.toString() == value) { "Export key must use canonical formatting" }
            return key
        }
    }
}
