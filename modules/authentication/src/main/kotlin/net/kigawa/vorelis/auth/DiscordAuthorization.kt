package net.kigawa.vorelis.auth

import io.ktor.http.URLBuilder
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration

class AuthorizationRequest(val url: String, val verifier: String)

@Serializable
private data class OAuthState(
    val redirect: String,
    val challenge: String,
    val expiresAtEpochSeconds: Long,
)

class DiscordAuthorization(
    secret: ByteArray,
    private val clientId: String,
    private val redirectUri: String,
    private val clock: Clock = Clock.systemUTC(),
) {
    val lifetime: Duration = Duration.ofMinutes(5)
    private val signed = SignedPayload(secret, "discord-state-v1", OAuthState.serializer())

    fun start(redirect: String): AuthorizationRequest {
        val verifier = randomNonce()
        val challenge = challenge(verifier)
        val state = signed.encode(OAuthState(redirect, challenge, clock.instant().plus(lifetime).epochSecond))
        val url = URLBuilder("https://discord.com/oauth2/authorize").apply {
            parameters.append("client_id", clientId)
            parameters.append("response_type", "code")
            parameters.append("redirect_uri", redirectUri)
            // 空白は %20 で送る（Ktor の parameters は + にする。Discord は %20 を想定）。
            encodedParameters.append("scope", "identify%20guilds")
            parameters.append("state", state)
            parameters.append("code_challenge", challenge)
            parameters.append("code_challenge_method", "S256")
        }.buildString()
        return AuthorizationRequest(url, verifier)
    }

    fun verify(state: String, verifier: String): String? {
        if (!verifierPattern.matches(verifier)) return null
        val claims = signed.decode(state) ?: return null
        if (claims.expiresAtEpochSeconds <= clock.instant().epochSecond) return null
        return claims.redirect.takeIf {
            MessageDigest.isEqual(claims.challenge.encodeToByteArray(), challenge(verifier).encodeToByteArray())
        }
    }

    private fun challenge(verifier: String) =
        MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray()).base64Url()

    private companion object {
        val verifierPattern = Regex("[A-Za-z0-9_-]{43}")
    }
}
