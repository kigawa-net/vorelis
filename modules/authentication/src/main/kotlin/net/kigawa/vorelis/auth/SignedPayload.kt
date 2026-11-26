package net.kigawa.vorelis.auth

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val base64UrlEncoder = Base64.getUrlEncoder().withoutPadding()
private val base64UrlDecoder = Base64.getUrlDecoder()
private val base64UrlCharacters = Regex("[A-Za-z0-9_-]+")
private val random = SecureRandom()

internal fun ByteArray.base64Url(): String = base64UrlEncoder.encodeToString(this)

internal fun randomNonce(): String = ByteArray(32).also(random::nextBytes).base64Url()

internal class SignedPayload<T>(secret: ByteArray, private val purpose: String, private val serializer: KSerializer<T>) {
    private val key = SecretKeySpec(secret, ALGORITHM)

    init {
        require(secret.size >= 32) { "VORELIS_SESSION_SECRET must be at least 32 bytes" }
    }

    fun encode(value: T): String {
        val payload = Json.encodeToString(serializer, value).encodeToByteArray().base64Url()
        return "$payload.${sign(payload).base64Url()}"
    }

    fun decode(token: String): T? {
        if (token.length > 16_384) return null
        val parts = token.split('.', limit = 3)
        if (parts.size != 2 || parts[1].length != 43) return null
        val signature = decodeBase64Url(parts[1]) ?: return null
        if (!MessageDigest.isEqual(sign(parts[0]), signature)) return null
        val payload = decodeBase64Url(parts[0]) ?: return null
        return try {
            Json.decodeFromString(serializer, payload.decodeToString(throwOnInvalidSequence = true))
        } catch (_: SerializationException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private fun sign(payload: String): ByteArray = Mac.getInstance(ALGORITHM).run {
        init(key)
        doFinal("$purpose.$payload".encodeToByteArray())
    }

    private fun decodeBase64Url(value: String): ByteArray? {
        if (!base64UrlCharacters.matches(value)) return null
        return try {
            base64UrlDecoder.decode(value).takeIf { it.base64Url() == value }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val ALGORITHM = "HmacSHA256"
    }
}
