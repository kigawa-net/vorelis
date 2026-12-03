package net.kigawa.vorelis.persistence

import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.Instant
import java.util.UUID

data class ChatMessage(
    val id: UUID,
    val sessionId: UUID,
    val messageId: ULong,
    val userId: ULong,
    val displayName: String?,
    val offsetMillis: Long,
    val text: String,
    val createdAt: Instant,
)

class ChatMessageRepository internal constructor(private val database: Database) {
    /**
     * Saves one Discord message. Retries of the same message are ignored
     * via (session_id, message_id) uniqueness.
     */
    fun save(
        sessionId: UUID,
        messageId: ULong,
        userId: ULong,
        displayName: String?,
        offsetMillis: Long,
        text: String,
    ): Unit = transaction(database) {
        ChatMessages.insertIgnore {
            it[id] = UUID.randomUUID()
            it[ChatMessages.sessionId] = sessionId
            it[ChatMessages.messageId] = messageId
            it[ChatMessages.userId] = userId
            it[ChatMessages.displayName] = displayName?.take(255)
            it[ChatMessages.offsetMillis] = offsetMillis.coerceAtLeast(0)
            it[ChatMessages.messageText] = text
        }
        Unit
    }

    fun listBySession(sessionId: UUID, limit: Int = 2000): List<ChatMessage> {
        require(limit in 1..5000) { "Limit must be between 1 and 5000" }
        return transaction(database) {
            ChatMessages.selectAll().where { ChatMessages.sessionId eq sessionId }
                .orderBy(ChatMessages.offsetMillis to SortOrder.ASC, ChatMessages.id to SortOrder.ASC)
                .limit(limit)
                .map {
                    ChatMessage(
                        it[ChatMessages.id], it[ChatMessages.sessionId], it[ChatMessages.messageId],
                        it[ChatMessages.userId], it[ChatMessages.displayName], it[ChatMessages.offsetMillis],
                        it[ChatMessages.messageText], it[ChatMessages.createdAt].toUtcInstant(),
                    )
                }
        }
    }

    fun countBySession(sessionId: UUID): Long = transaction(database) {
        ChatMessages.selectAll().where { ChatMessages.sessionId eq sessionId }.count()
    }

    fun hasMessages(sessionId: UUID): Boolean = transaction(database) {
        ChatMessages.selectAll().where {
            (ChatMessages.sessionId eq sessionId) and (ChatMessages.messageText neq "")
        }.limit(1).count() > 0
    }
}
