package archive.grant

import java.security.KeyPairGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrantKeysTest {
    private val pair = GrantKeys.generate()
    private val privatePem = GrantKeys.privateKeyPem(pair.private)
    private val publicPem = GrantKeys.publicKeyPem(pair.public)
    private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    private fun oneLine(pem: String) = pem.trim().replace("\n", "\\n")

    @Test
    fun `PEM keys read back as a working pair, in the one-line form too`() {
        val private = GrantKeys.privateKey(Grants.pemFromEnv(oneLine(privatePem))!!)
        val public = GrantKeys.publicKey(Grants.pemFromEnv(oneLine(publicPem))!!)
        val token = GrantJws.sign(GrantFixtures.claims(GrantAction.DELETE), private)
        assertEquals(GrantAction.DELETE, GrantJws.open(token, public).action)
        assertEquals(pair.public, GrantKeys.publicKey(publicPem.replace("\n", "\r\n")))
        assertTrue(privatePem.startsWith("-----BEGIN PRIVATE"))
        assertTrue(publicPem.startsWith("-----BEGIN PUBLIC KEY-----\n"))
    }

    @Test
    fun `an unusable private key names the variable and the problem`() {
        val rsaPem = "-----BEGIN PRIVATE" + " KEY-----\n" + java.util.Base64.getMimeEncoder().encodeToString(rsa.private.encoded) +
            "\n-----END PRIVATE" + " KEY-----"
        val cases = listOf(
            "not a key" to "ARCHIVE_GRANT_PRIVATE_KEY is not a PEM private key",
            publicPem to "ARCHIVE_GRANT_PRIVATE_KEY is not a PEM private key",
            privatePem.replace("M", "!") to "ARCHIVE_GRANT_PRIVATE_KEY is not a PEM private key",
            rsaPem to "ARCHIVE_GRANT_PRIVATE_KEY must be an Ed25519 key",
        )
        for ((pem, message) in cases) {
            val error = assertFailsWith<IllegalArgumentException> { GrantKeys.privateKey(pem) }
            assertTrue(error.message.orEmpty().startsWith(message), error.message)
            assertNull(error.cause)
        }
    }

    @Test
    fun `an unusable public key names the variable and the problem`() {
        val rsaPem = GrantKeys.publicKeyPem(pair.public).replace(
            Regex("(?s)(-----BEGIN PUBLIC KEY-----\n).*(\n-----END)"),
            "$1" + java.util.Base64.getMimeEncoder().encodeToString(rsa.public.encoded).replace("\r\n", "\n") + "$2",
        )
        val cases = listOf(
            privatePem to "ARCHIVE_GRANT_PUBLIC_KEY holds a private key",
            "not a key" to "ARCHIVE_GRANT_PUBLIC_KEY is not a PEM public key",
            rsaPem to "ARCHIVE_GRANT_PUBLIC_KEY must be an Ed25519 key",
        )
        for ((pem, message) in cases) {
            val error = assertFailsWith<IllegalArgumentException> { GrantKeys.publicKey(pem) }
            assertTrue(error.message.orEmpty().startsWith(message), error.message)
            assertNull(error.cause)
        }
    }

    @Test
    fun `no message carries any of the key`() {
        val body = privatePem.lines()[1]
        val damaged = privatePem.replace(body, body.reversed())
        for (attempt in listOf({ GrantKeys.privateKey(damaged) }, { GrantKeys.publicKey(privatePem) })) {
            val error = assertFailsWith<IllegalArgumentException> { attempt() }
            assertFalse(body in error.message.orEmpty() || body.reversed() in error.message.orEmpty())
        }
    }
}
