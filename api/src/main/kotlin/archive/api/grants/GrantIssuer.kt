package archive.api.grants

import archive.api.config.Settings
import archive.api.contract.AcceptedMime
import archive.api.contract.ErrorCode
import archive.api.http.ApiException
import archive.grant.CompleteGrant
import archive.grant.DeleteGrant
import archive.grant.GrantAction
import archive.grant.GrantClaims
import archive.grant.GrantEnvelope
import archive.grant.GrantJws
import archive.grant.GrantKeys
import archive.grant.Grants
import archive.grant.UploadGrant
import archive.grant.ViewGrant
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.security.PrivateKey
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.UUID

data class IssuedGrant(val token: String, val expiresAt: Instant)

/** What a route asks to be signed; the issuer adds iss, aud, iat, exp and jti (archive.grant). sub: the account. */
sealed interface GrantRequest {
    val sub: String
    val action: GrantAction

    data class Upload(override val sub: String, val uploadId: UUID, val folderId: UUID, val size: Long, val mime: AcceptedMime) : GrantRequest {
        override val action get() = GrantAction.UPLOAD
    }

    data class Complete(override val sub: String, val uploadId: UUID) : GrantRequest {
        override val action get() = GrantAction.COMPLETE
    }

    data class View(override val sub: String, val assetId: UUID, val blobId: String, val filename: String) : GrantRequest {
        override val action get() = GrantAction.VIEW
    }

    data class Delete(override val sub: String, val blobId: String) : GrantRequest {
        override val action get() = GrantAction.DELETE
    }
}

/** Signs grants with the api's Ed25519 private key (ARCHIVE_GRANT_PRIVATE_KEY). */
fun interface GrantIssuer {
    fun issue(request: GrantRequest): IssuedGrant
}

/** Without a key the api still starts (browsing needs no grants) and answers 503 for every grant. */
object GrantsNotSetUp : GrantIssuer {
    override fun issue(request: GrantRequest): IssuedGrant =
        throw ApiException(503, ErrorCode.NOT_IMPLEMENTED, "Grants are not set up on this server.")
}

/**
 * One action, one id, the action's TTL from now, a random jti. A request
 * whose ids, size, type or name don't fit the grant format is a bug in the
 * route, so it is refused (500, logged) rather than signed.
 */
class Ed25519GrantIssuer(
    private val key: PrivateKey,
    private val clock: Clock,
    private val random: SecureRandom = SecureRandom(),
) : GrantIssuer {
    override fun issue(request: GrantRequest): IssuedGrant {
        val iat = clock.instant().epochSecond
        val exp = iat + request.action.ttlSeconds
        val claims = try {
            claimsFor(request, GrantEnvelope(Grants.ISSUER, Grants.AUDIENCE, request.sub, newJti(), iat, exp))
        } catch (problem: IllegalArgumentException) {
            throw IllegalArgumentException("Refusing to sign a ${request.action.wire} grant: ${problem.message}")
        }
        return IssuedGrant(GrantJws.sign(claims, key), Instant.ofEpochSecond(exp))
    }

    private fun claimsFor(request: GrantRequest, envelope: GrantEnvelope): GrantClaims = when (request) {
        is GrantRequest.Upload -> UploadGrant(envelope, request.uploadId.toString(), request.folderId.toString(), request.size, request.mime.wire)
        is GrantRequest.Complete -> CompleteGrant(envelope, request.uploadId.toString())
        is GrantRequest.View -> ViewGrant(envelope, request.assetId.toString(), request.blobId, request.filename)
        is GrantRequest.Delete -> DeleteGrant(envelope, request.blobId)
    }

    private fun newJti(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(random::nextBytes))
}

object GrantIssuers {
    /** A key that is set but unusable stops the api at start-up; the message names the variable, never the key. */
    fun fromEnv(settings: Settings, clock: Clock): GrantIssuer {
        val pem = Grants.pemFromEnv(settings.get(Grants.PRIVATE_KEY_ENV)) ?: return GrantsNotSetUp
        return Ed25519GrantIssuer(GrantKeys.privateKey(pem), clock)
    }
}

@Configuration(proxyBeanMethods = false)
class GrantsConfig {
    @Bean
    fun grantIssuer(environment: Environment, clock: Clock): GrantIssuer = GrantIssuers.fromEnv({ environment.getProperty(it) }, clock)
}
