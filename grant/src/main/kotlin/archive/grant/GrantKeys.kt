package archive.grant

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Ed25519 keys as PEM: PKCS#8 for the api's private key, X.509 (SPKI) for the
 * store's public key. Errors name the variable, never its value, and carry no
 * cause, so no part of a key reaches a log.
 */
object GrantKeys {
    private const val PRIVATE_LABEL = "PRIVATE KEY"
    private const val PUBLIC_LABEL = "PUBLIC KEY"
    private const val MAKE_A_PAIR = "Make a pair with scripts/grant-keys.sh."

    fun generate(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    fun privateKeyPem(key: PrivateKey): String = pem(PRIVATE_LABEL, key.encoded)

    fun publicKeyPem(key: PublicKey): String = pem(PUBLIC_LABEL, key.encoded)

    fun privateKey(pem: String, variable: String = Grants.PRIVATE_KEY_ENV): PrivateKey {
        val der = der(pem, PRIVATE_LABEL) ?: throw IllegalArgumentException("$variable is not a PEM private key. $MAKE_A_PAIR")
        return try {
            KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(der))
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("$variable must be an Ed25519 key. $MAKE_A_PAIR")
        }
    }

    fun publicKey(pem: String, variable: String = Grants.PUBLIC_KEY_ENV): PublicKey {
        if (PRIVATE_LABEL in pem) {
            throw IllegalArgumentException("$variable holds a private key. The store gets only the public half.")
        }
        val der = der(pem, PUBLIC_LABEL) ?: throw IllegalArgumentException("$variable is not a PEM public key. $MAKE_A_PAIR")
        return try {
            KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(der))
        } catch (_: GeneralSecurityException) {
            throw IllegalArgumentException("$variable must be an Ed25519 key. $MAKE_A_PAIR")
        }
    }

    private fun pem(label: String, der: ByteArray): String =
        "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $label-----\n"

    private fun der(pem: String, label: String): ByteArray? {
        val lines = pem.trim().lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 3 || lines.first() != "-----BEGIN $label-----" || lines.last() != "-----END $label-----") {
            return null
        }
        return runCatching { Base64.getDecoder().decode(lines.subList(1, lines.size - 1).joinToString("")) }.getOrNull()
    }
}
