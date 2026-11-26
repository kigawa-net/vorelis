package net.kigawa.vorelis.auth

import kotlinx.serialization.Serializable
import java.time.Clock
import java.time.Duration

@Serializable
data class SessionClaims(
    val userId: String,
    val guildIds: Set<String>,
    val expiresAtEpochSeconds: Long,
    val nonce: String,
)

class SessionTokens(
    secret: ByteArray,
    private val clock: Clock = Clock.systemUTC(),
) {
    val lifetime: Duration = Duration.ofHours(8)
    private val signed = SignedPayload(secret, "session-v1", SessionClaims.serializer())

    fun issue(userId: String, guildIds: Set<String>): String =
        signed.encode(SessionClaims(userId, guildIds, clock.instant().plus(lifetime).epochSecond, randomNonce()))

    fun verify(token: String): SessionClaims? =
        signed.decode(token)?.takeIf {
            it.expiresAtEpochSeconds > clock.instant().epochSecond && it.userId.isNotBlank() && it.nonce.isNotBlank()
        }
}
