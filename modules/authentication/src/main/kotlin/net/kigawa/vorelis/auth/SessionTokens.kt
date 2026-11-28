package net.kigawa.vorelis.auth

import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Duration

@Serializable
data class SessionClaims(
    val userId: String,
    val guildIds: Set<String>,
    val manageGuildIds: Set<String>,
    val expiresAtEpochSeconds: Long,
    val nonce: String,
)

class SessionTokens(
    secret: ByteArray,
    private val clock: Clock = Clock.systemUTC(),
) {
    val lifetime: Duration = Duration.ofHours(8)
    private val signed = SignedPayload(secret, "session-v1", SessionClaims.serializer())

    /** [manageGuildIds] is capped at [MAX_MANAGE_GUILDS] and restricted to [guildIds] to bound the token size. */
    fun issue(userId: String, guildIds: Set<String>, manageGuildIds: Set<String> = emptySet()): String =
        signed.encode(
            SessionClaims(
                userId, guildIds, manageGuildIds.filter { it in guildIds }.sorted().take(MAX_MANAGE_GUILDS).toSet(),
                clock.instant().plus(lifetime).epochSecond, randomNonce(),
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
