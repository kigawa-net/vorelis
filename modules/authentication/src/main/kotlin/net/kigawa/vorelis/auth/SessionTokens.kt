package net.kigawa.vorelis.auth

import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Duration

@Serializable
data class SessionClaims(
    val userId: String,
    /** Internal guild IDs. Only set on sessions issued before Discord IDs were stored (legacy tokens). */
    val guildIds: Set<String> = emptySet(),
    val manageGuildIds: Set<String> = emptySet(),
    /**
     * Discord guild IDs. The API resolves these to internal IDs on every request so a guild the bot
     * joins after login becomes visible without signing in again.
     */
    val discordGuildIds: Set<String> = emptySet(),
    val manageDiscordGuildIds: Set<String> = emptySet(),
    val expiresAtEpochSeconds: Long,
    val nonce: String,
)

class SessionTokens(
    secret: ByteArray,
    private val clock: Clock = Clock.systemUTC(),
) {
    val lifetime: Duration = Duration.ofHours(8)

    // v2 stores Discord guild IDs. Bumping the purpose invalidates v1 sessions, which pinned the guild
    // list captured at login and therefore hid guilds the bot joined later.
    private val signed = SignedPayload(secret, "session-v2", SessionClaims.serializer())

    /**
     * [manageGuildIds] is capped at [MAX_MANAGE_GUILDS] and restricted to [guildIds] to bound the token size.
     * Pass [discordGuildIds] from the Discord OAuth response so membership can be refreshed on each request;
     * internal IDs are only needed when Discord IDs are unavailable.
     */
    fun issue(
        userId: String,
        guildIds: Set<String> = emptySet(),
        manageGuildIds: Set<String> = emptySet(),
        discordGuildIds: Set<String> = emptySet(),
        manageDiscordGuildIds: Set<String> = emptySet(),
    ): String =
        signed.encode(
            SessionClaims(
                userId = userId,
                guildIds = guildIds,
                manageGuildIds = manageGuildIds.filter { it in guildIds }.sorted().take(MAX_MANAGE_GUILDS).toSet(),
                discordGuildIds = discordGuildIds,
                manageDiscordGuildIds = manageDiscordGuildIds.filter { it in discordGuildIds }.sorted()
                    .take(MAX_MANAGE_GUILDS).toSet(),
                expiresAtEpochSeconds = clock.instant().plus(lifetime).epochSecond,
                nonce = randomNonce(),
            ),
        )

    fun verify(token: String): SessionClaims? =
        signed.decode(token)?.takeIf {
            it.expiresAtEpochSeconds > clock.instant().epochSecond && it.userId.isNotBlank() && it.nonce.isNotBlank()
        }

    companion object {
        const val MAX_MANAGE_GUILDS = 50
    }
}
