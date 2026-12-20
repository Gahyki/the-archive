package archive.store.testing

import archive.grant.CompleteGrant
import archive.grant.DeleteGrant
import archive.grant.GrantAction
import archive.grant.GrantClaims
import archive.grant.GrantEnvelope
import archive.grant.Grants
import archive.grant.UploadGrant
import archive.grant.ViewGrant
import archive.store.grants.GrantRefused
import archive.store.grants.GrantVerifier
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.security.SecureRandom
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Grants for store tests: "test-grant.<random>" tokens that stand for claims
 * kept here, checked for their action and exp against the real time. The
 * signature check is GrantVerifier's, with its own tests.
 */
object TestGrants {
    private val issued = ConcurrentHashMap<String, GrantClaims>()
    private val random = SecureRandom()

    fun upload(uploadId: String, folderId: String, size: Long, mime: String, expiresIn: Long = 600): String =
        issue(expiresIn) { UploadGrant(it, uploadId, folderId, size, mime) }

    fun complete(uploadId: String): String = issue(120) { CompleteGrant(it, uploadId) }

    fun view(blobId: String, filename: String = "photo.jpg", expiresIn: Long = 600): String =
        issue(expiresIn) { ViewGrant(it, UUID.randomUUID().toString(), blobId, filename) }

    fun delete(blobId: String): String = issue(120) { DeleteGrant(it, blobId) }

    fun claimsOf(token: String?): GrantClaims? = token?.let(issued::get)

    private fun issue(expiresIn: Long, claims: (GrantEnvelope) -> GrantClaims): String {
        val now = Instant.now().epochSecond
        val envelope = GrantEnvelope(Grants.ISSUER, Grants.AUDIENCE, "test:owner", hex(12), now, now + expiresIn)
        val token = "test-grant.${hex(16)}"
        issued[token] = claims(envelope)
        return token
    }

    private fun hex(bytes: Int) = HexFormat.of().formatHex(ByteArray(bytes).also(random::nextBytes))
}

class TestGrantVerifier : GrantVerifier {
    override fun verify(token: String?, action: GrantAction): GrantClaims {
        val claims = TestGrants.claimsOf(token) ?: throw GrantRefused()
        if (claims.action != action || claims.envelope.exp <= Instant.now().epochSecond) {
            throw GrantRefused()
        }
        return claims
    }
}

/** Puts the test verifier in front of the store's own, for tests that start the app through StoreHttpTest. */
@TestConfiguration(proxyBeanMethods = false)
class TestGrantsConfiguration {
    @Bean
    @Primary
    fun testGrantVerifier(): GrantVerifier = TestGrantVerifier()
}
