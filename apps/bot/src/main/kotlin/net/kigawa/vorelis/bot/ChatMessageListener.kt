package net.kigawa.vorelis.bot

import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.kigawa.vorelis.persistence.MariaDbPersistence
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Saves text posted to the recording voice channel while a session is running.
 * Voice channels can receive messages with the same channel ID; only those are kept.
 * Bot authors are ignored. Authors without recording consent are ignored.
 */
internal class ChatMessageListener(
    private val control: RecordingControl,
    private val consent: ConsentService,
    private val persistence: MariaDbPersistence,
    private val maxTextChars: Int = MAX_TEXT_CHARS,
) : ListenerAdapter() {
    private val log = LoggerFactory.getLogger(ChatMessageListener::class.java)

    override fun onMessageReceived(event: MessageReceivedEvent) {
        if (!event.isFromGuild) return
        if (event.author.isBot) return
        val (channelId, sessionId) = control.activeSession() ?: return
        if (event.channel.idLong.toULong() != channelId) return
        val userId = event.author.idLong.toULong()
        if (!consent.isAllowed(userId)) return
        val content = event.message.contentDisplay.trim()
        val attachments = event.message.attachments.mapNotNull { it.fileName.takeIf { name -> name.isNotBlank() } }
        val text = buildString {
            append(content)
            if (attachments.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append("[添付: ${attachments.joinToString(", ").take(500)}]")
            }
        }.trim().take(maxTextChars)
        if (text.isBlank()) return
        try {
            val startedAt = persistence.sessions.find(sessionId)?.startedAt ?: Instant.now()
            val offset = Instant.now().toEpochMilli() - startedAt.toEpochMilli()
            persistence.chatMessages.save(
                sessionId, event.messageIdLong.toULong(), userId,
                event.member?.effectiveName ?: event.author.name,
                offset.coerceAtLeast(0), text,
            )
        } catch (failure: Exception) {
            log.warn("Could not save chat message for session {} ({})", sessionId, failure.javaClass.simpleName)
        }
    }

    companion object {
        const val MAX_TEXT_CHARS = 2000
    }
}
