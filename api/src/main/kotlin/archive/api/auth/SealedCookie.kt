package archive.api.auth

import tools.jackson.core.JacksonException
import tools.jackson.databind.node.ObjectNode
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * A cookie value only this api can make or read: base64url of a version
 * byte, a random 96-bit nonce and the AES-256-GCM sealed JSON object. The
 * key is HMAC-SHA256 of the purpose under ARCHIVE_SESSION_SECRET, so the
 * state and session cookies have separate keys; the cookie's name is
 * associated data, so a value moved to another cookie doesn't open. The
 * payload is a JsonNode tree, never a class Jackson reflects on (native image).
 */
class SealedCookie(secret: ByteArray, purpose: String, val name: String) {
    private val key: SecretKeySpec
    private val associated = byteArrayOf(VERSION) + name.toByteArray(Charsets.UTF_8)

    init {
        require(secret.size >= OidcSettings.MIN_SESSION_SECRET_BYTES) { "The session secret is too short." }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        key = SecretKeySpec(mac.doFinal("archive-cookie-v$VERSION:$purpose".toByteArray(Charsets.UTF_8)), "AES")
    }

    fun seal(payload: ObjectNode): String {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce))
        cipher.updateAAD(associated)
        val sealed = encoder.encodeToString(byteArrayOf(VERSION) + nonce + cipher.doFinal(strictJson.writeValueAsBytes(payload)))
        check(sealed.length <= MAX_VALUE_LENGTH) { "The sealed cookie is too long." }
        return sealed
    }

    /** The payload, or null for a value this api didn't seal under this name and purpose, or that was changed. */
    fun open(value: String?): ObjectNode? {
        if (value == null || value.length > MAX_VALUE_LENGTH) {
            return null
        }
        val bytes = canonicalBase64url(value) ?: return null
        if (bytes.size < 1 + NONCE_BYTES + TAG_BITS / 8 || bytes[0] != VERSION) {
            return null
        }
        val plain = try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, bytes, 1, NONCE_BYTES))
            cipher.updateAAD(associated)
            cipher.doFinal(bytes, 1 + NONCE_BYTES, bytes.size - 1 - NONCE_BYTES)
        } catch (_: GeneralSecurityException) {
            return null
        }
        return try {
            strictJson.readTree(plain) as? ObjectNode
        } catch (_: JacksonException) {
            null
        }
    }

    companion object {
        const val VERSION: Byte = 1

        /** Browsers keep cookies of up to 4096 bytes, name and attributes included. */
        const val MAX_VALUE_LENGTH = 3800

        private const val CIPHER = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val TAG_BITS = 128
        private val encoder = Base64.getUrlEncoder().withoutPadding()
        private val random = SecureRandom()
    }
}
