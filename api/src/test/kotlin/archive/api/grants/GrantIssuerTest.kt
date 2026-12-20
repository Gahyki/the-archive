package archive.api.grants

import archive.api.config.Settings
import archive.api.contract.AcceptedMime
import archive.api.http.ApiException
import archive.grant.CompleteGrant
import archive.grant.DeleteGrant
import archive.grant.GrantAction
import archive.grant.GrantChecker
import archive.grant.GrantEnvelope
import archive.grant.GrantKeys
import archive.grant.Grants
import archive.grant.UploadGrant
import archive.grant.ViewGrant
import java.security.KeyPairGenerator
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GrantIssuerTest {
    private val pair = GrantKeys.generate()
    private val now = Instant.parse("2026-12-17T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val checker = GrantChecker(pair.public)

    private val uploadId = UUID.fromString("40000000-0000-4000-8000-000000000001")
    private val folderId = UUID.fromString("10000000-0000-4000-8000-000000000001")
    private val assetId = UUID.fromString("30000000-0000-4000-8000-000000000001")
    private val blobId = "0123456789abcdef0123456789abcdef"
    private val sub = "dev:owner@example.com"

    private val requests = listOf(
        GrantRequest.Upload(sub, uploadId, folderId, 1234, AcceptedMime.HEIC),
        GrantRequest.Complete(sub, uploadId),
        GrantRequest.View(sub, assetId, blobId, "Beach, 2010.jpg"),
        GrantRequest.Delete(sub, blobId),
    )

    private fun issuer(pem: String = GrantKeys.privateKeyPem(pair.private)) =
        GrantIssuers.fromEnv(Settings(mapOf(Grants.PRIVATE_KEY_ENV to pem)::get), clock)

    private fun payload(token: String): Map<*, *> =
        tools.jackson.databind.json.JsonMapper.builder().build().readValue(Base64.getUrlDecoder().decode(token.split('.')[1]), Map::class.java)

    @Test
    fun `signs each action with EdDSA, its own claims, a random jti and the action's TTL`() {
        val jtis = mutableSetOf<String>()
        for (request in requests) {
            val grant = issuer().issue(request)
            assertEquals("""{"alg":"EdDSA"}""", String(Base64.getUrlDecoder().decode(grant.token.substringBefore('.'))))
            val claims = checker.check(grant.token, request.action, now)
            val envelope = claims.envelope
            val exp = now.epochSecond + request.action.ttlSeconds
            assertEquals(GrantEnvelope(Grants.ISSUER, Grants.AUDIENCE, sub, envelope.jti, now.epochSecond, exp), envelope)
            assertEquals(22, envelope.jti.length)
            jtis += envelope.jti
            assertEquals(Instant.ofEpochSecond(exp), grant.expiresAt)
            val expected = when (request) {
                is GrantRequest.Upload -> UploadGrant(envelope, uploadId.toString(), folderId.toString(), 1234, "image/heic")
                is GrantRequest.Complete -> CompleteGrant(envelope, uploadId.toString())
                is GrantRequest.View -> ViewGrant(envelope, assetId.toString(), blobId, "Beach, 2010.jpg")
                is GrantRequest.Delete -> DeleteGrant(envelope, blobId)
            }
            assertEquals(expected, claims)
        }
        assertEquals(requests.size, jtis.size)
        assertFalse(checker.check(issuer().issue(requests[3]).token, GrantAction.DELETE, now).envelope.jti in jtis)
    }

    @Test
    fun `the payload holds only the action's claims`() {
        val keys = payload(issuer().issue(requests[3]).token).keys
        assertEquals(setOf("iss", "aud", "sub", "jti", "iat", "exp", "act", "blobId"), keys)
    }

    @Test
    fun `accepts the one-line key form scripts-grant-keys writes`() {
        val oneLine = GrantKeys.privateKeyPem(pair.private).trim().replace("\n", "\\n")
        assertTrue(issuer(oneLine).issue(requests[1]).token.isNotEmpty())
    }

    @Test
    fun `refuses to sign a grant whose ids, size, type or name are wrong`() {
        val bad = listOf(
            GrantRequest.View(sub, assetId, "../../etc/passwd", "a.jpg"),
            GrantRequest.View(sub, assetId, blobId.uppercase(), "a.jpg"),
            GrantRequest.View(sub, assetId, blobId, ""),
            GrantRequest.View(sub, assetId, blobId, "line\nbreak.jpg"),
            GrantRequest.View(sub, assetId, blobId, "x".repeat(256)),
            GrantRequest.Upload(sub, uploadId, folderId, 0, AcceptedMime.JPEG),
            GrantRequest.Upload(sub, uploadId, folderId, -1, AcceptedMime.JPEG),
            GrantRequest.Delete(sub, "x"),
            GrantRequest.Complete("", uploadId),
        )
        for (request in bad) {
            val error = assertFailsWith<IllegalArgumentException>(request.toString()) { issuer().issue(request) }
            assertTrue(error.message.orEmpty().startsWith("Refusing to sign a ${request.action.wire} grant"), error.message)
        }
    }

    @Test
    fun `without a key it still starts, and answers 503 for every grant`() {
        for (env in listOf(emptyMap(), mapOf(Grants.PRIVATE_KEY_ENV to ""), mapOf(Grants.PRIVATE_KEY_ENV to "  "))) {
            val issuer = GrantIssuers.fromEnv(Settings(env::get), clock)
            for (request in requests) {
                val error = assertFailsWith<ApiException> { issuer.issue(request) }
                assertEquals(503, error.status)
                assertEquals("not_implemented", error.code.wire)
            }
        }
    }

    @Test
    fun `a key that is set but unusable stops the api at start-up, without repeating it`() {
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rsaPem = GrantKeys.privateKeyPem(pair.private).lines().let { lines ->
            listOf(lines.first()) + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(rsa.private.encoded).lines() + lines[lines.size - 2]
        }.joinToString("\n")
        val cases = listOf(
            "not a key" to "ARCHIVE_GRANT_PRIVATE_KEY is not a PEM private key",
            GrantKeys.publicKeyPem(pair.public) to "ARCHIVE_GRANT_PRIVATE_KEY is not a PEM private key",
            rsaPem to "ARCHIVE_GRANT_PRIVATE_KEY must be an Ed25519 key",
        )
        for ((pem, message) in cases) {
            val error = assertFailsWith<IllegalArgumentException> { issuer(pem) }
            assertTrue(error.message.orEmpty().startsWith(message), error.message)
            for (line in pem.lines().filter { it.length > 8 && !it.startsWith("-----") }) {
                assertFalse(line in error.message.orEmpty())
            }
        }
    }
}
