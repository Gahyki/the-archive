package archive.api.auth

import archive.grant.GrantFixtures
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec
import java.time.Instant
import java.util.Base64

/** Settings, keys and hand-made ID tokens for the OIDC client's tests. Keys are made at run time. */
object OidcFixtures {
    val NOW: Instant = GrantFixtures.NOW
    val NOW_SECONDS = NOW.epochSecond

    const val CLIENT_ID = "archive"
    const val CLIENT_SECRET = "fake-client-secret-0123456789abcdefghijklmnopqrstuv"
    const val KID = "fake-key-1"
    const val NONCE = "fake-nonce-0123456789abcdefghijklmnopqrstuvwxyz"
    const val SUB = "user_123"
    const val REDIRECT_URL = "http://127.0.0.1:4720/api/auth/callback"

    val key: KeyPair = rsa(2048)
    val otherKey: KeyPair = rsa(2048)

    val HEADER = mapOf("alg" to "RS256", "kid" to KID, "typ" to "JWT")

    private val json = JsonMapper.builder().build()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    fun rsa(bits: Int, exponent: BigInteger = RSAKeyGenParameterSpec.F4): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(RSAKeyGenParameterSpec(bits, exponent)) }.generateKeyPair()

    fun settings(issuer: String, clientId: String = CLIENT_ID, clientSecret: String = CLIENT_SECRET) =
        OidcSettings(issuer, clientId, clientSecret, REDIRECT_URL, ByteArray(32) { (it + 1).toByte() })

    /** The claims TheWeb puts in an ID token; null in overrides removes one. */
    fun claims(issuer: String, overrides: Map<String, Any?> = emptyMap()): Map<String, Any?> = (
        mapOf(
            "iss" to issuer,
            "sub" to SUB,
            "aud" to CLIENT_ID,
            "iat" to NOW_SECONDS,
            "exp" to NOW_SECONDS + 300,
            "auth_time" to NOW_SECONDS - 10,
            "nonce" to NONCE,
            "email" to "premium@example.com",
            "email_verified" to true,
            "role" to "premium",
        ) + overrides
        ).filterValues { it != null }

    /** A token signed by hand with SHA256withRSA, for what a provider should never send too. */
    fun signed(payload: Any, header: Any = HEADER, key: PrivateKey = this.key.private): String {
        val input = encode(header) + "." + encode(payload)
        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(key)
        signer.update(input.toByteArray())
        return input + "." + base64.encodeToString(signer.sign())
    }

    fun encode(value: Any): String = base64.encodeToString(if (value is String) value.toByteArray() else json.writeValueAsBytes(value))

    /** The public key as a JWK, n and e in their shortest form. */
    fun jwk(key: RSAPublicKey, kid: String = KID): Map<String, Any> =
        mapOf("kty" to "RSA", "use" to "sig", "alg" to "RS256", "kid" to kid, "n" to unsigned(key.modulus), "e" to unsigned(key.publicExponent))

    fun unsigned(value: BigInteger): String {
        val bytes = value.toByteArray()
        return base64.encodeToString(if (bytes.size > 1 && bytes[0] == 0.toByte()) bytes.copyOfRange(1, bytes.size) else bytes)
    }
}
