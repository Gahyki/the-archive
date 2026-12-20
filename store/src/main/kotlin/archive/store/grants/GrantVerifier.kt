package archive.store.grants

import archive.grant.CompleteGrant
import archive.grant.DeleteGrant
import archive.grant.GrantAction
import archive.grant.GrantChecker
import archive.grant.GrantClaims
import archive.grant.GrantKeys
import archive.grant.GrantProblem
import archive.grant.GrantRefusal
import archive.grant.Grants
import archive.grant.UploadGrant
import archive.grant.ViewGrant
import archive.store.contract.AcceptedMime
import archive.store.contract.ErrorCode
import archive.store.contract.StoreHeaders
import archive.store.http.StoreException
import jakarta.servlet.http.HttpServletRequest
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Any refusal of a grant: 401 grant_refused. The message is for people; why it was refused goes to the log. */
class GrantRefused(message: String = "This request needs a valid grant.") :
    StoreException(401, ErrorCode.GRANT_REFUSED, message)

/**
 * Checks a grant against the api's public key (ARCHIVE_GRANT_PUBLIC_KEY):
 * signature, alg, iss, aud, iat and exp (archive.grant.GrantChecker), act,
 * and the declared type. Throws GrantRefused otherwise. RouteGrants also
 * checks the grant's id matches the path.
 */
fun interface GrantVerifier {
    fun verify(token: String?, action: GrantAction): GrantClaims
}

/** Without a public key every grant is refused. */
object RefuseEveryGrant : GrantVerifier {
    override fun verify(token: String?, action: GrantAction): GrantClaims = throw GrantRefused("Grants are not set up yet.")
}

/** Refusals are logged with their cause and the times involved, never the token; each kind at most once a minute. */
class Ed25519GrantVerifier(
    private val checker: GrantChecker,
    private val clock: Clock,
    private val refusals: RefusalLog = RefusalLog(clock),
) : GrantVerifier {
    override fun verify(token: String?, action: GrantAction): GrantClaims {
        if (token.isNullOrEmpty()) {
            throw GrantRefused(NEEDS_GRANT)
        }
        val now = clock.instant()
        val claims = try {
            checker.check(token, action, now)
        } catch (refusal: GrantRefusal) {
            refusals.note(refusal.problem, lineFor(refusal, action, now))
            throw GrantRefused(messageFor(refusal.problem))
        }
        if (claims is UploadGrant && AcceptedMime.fromWire(claims.mime) == null) {
            refusals.note(GrantProblem.CLAIMS, claimsLine(action, "mime is not a type the store takes"))
            throw GrantRefused(INVALID)
        }
        return claims
    }

    private fun lineFor(refusal: GrantRefusal, action: GrantAction, now: Instant): String {
        val clockReads = "the store's clock reads ${now.truncatedTo(ChronoUnit.MILLIS)}"
        val issued = refusal.iat?.let { Instant.ofEpochSecond(it).toString() } ?: "unknown"
        return when (refusal.problem) {
            GrantProblem.EXPIRED ->
                "refused an expired ${action.wire} grant issued $issued; $clockReads. If new grants fail like this too, the PC's clock is fast."
            GrantProblem.ISSUED_LATER -> "refused ${grantOf(action)} issued $issued; $clockReads. The PC's clock is slow."
            GrantProblem.SIGNATURE ->
                "refused a grant whose signature doesn't match ${Grants.PUBLIC_KEY_ENV}. " +
                    "If every grant fails like this, that key isn't the pair of the api's private key."
            GrantProblem.CLAIMS -> claimsLine(action, refusal.detail)
            GrantProblem.LIFETIME -> "refused ${grantOf(action)} that lives longer than ${action.ttlSeconds} s."
            else -> "refused ${grantOf(action)} (${refusal.problem.name.lowercase()}: ${refusal.detail})."
        }
    }

    private fun claimsLine(action: GrantAction, detail: String) =
        "refused ${grantOf(action)} whose claims this store doesn't accept ($detail). Are the api and the store the same version?"

    private fun messageFor(problem: GrantProblem) = when (problem) {
        GrantProblem.EXPIRED -> "This grant has expired. Ask the app for a new one."
        GrantProblem.ISSUED_LATER -> "This grant was issued later than the store's clock says it is now. The PC's clock looks wrong."
        GrantProblem.WRONG_ACTION -> DIFFERENT_ACTION
        else -> INVALID
    }

    companion object {
        const val NEEDS_GRANT = "This request needs a grant."
        const val INVALID = "This grant is not valid."
        const val DIFFERENT_ACTION = "This grant is for a different action."
    }
}

/** "a view grant", "an upload grant", for log lines. */
private fun grantOf(action: GrantAction) = (if (action == GrantAction.UPLOAD) "an " else "a ") + "${action.wire} grant"

/** Each kind of refusal is logged at most once per [intervalSeconds], so a stream of bad tokens can't flood the log. */
class RefusalLog(
    private val clock: Clock,
    private val intervalSeconds: Long = INTERVAL_SECONDS,
    private val log: (String) -> Unit = { logger.warn(it) },
) {
    private val last = mutableMapOf<GrantProblem, Instant>()

    fun note(kind: GrantProblem, line: String) {
        val now = clock.instant()
        synchronized(last) {
            val previous = last[kind]
            if (previous != null && now < previous.plusSeconds(intervalSeconds)) {
                return
            }
            last[kind] = now
        }
        log("Archive store: $line")
    }

    companion object {
        const val INTERVAL_SECONDS = 60L

        private val logger = LoggerFactory.getLogger(RefusalLog::class.java)
    }
}

object GrantTokens {
    private val BEARER = Regex("^Bearer ([A-Za-z0-9._~+/=-]+)$")

    /**
     * The grant from "Authorization: Bearer", or from ?grant= where the route
     * allows it (renditions). There the whole query is read first, even with
     * a header grant: Tomcat throws on a bad percent escape only at the first
     * read and later reads see part of the query, so a query that can't be
     * decoded is a refused grant here, never a 500 or half a query later.
     */
    fun fromRequest(request: HttpServletRequest, allowQuery: Boolean): String? {
        val query = if (allowQuery) wholeQuery(request) else null
        val headers = request.getHeaders("Authorization").toList()
        if (headers.isNotEmpty()) {
            return if (headers.size == 1) BEARER.matchEntire(headers[0])?.groupValues?.get(1) else null
        }
        val values = query?.get(StoreHeaders.GRANT_QUERY) ?: return null
        return values.singleOrNull()?.ifEmpty { null }
    }

    private fun wholeQuery(request: HttpServletRequest): Map<String, Array<String>> = try {
        request.parameterMap
    } catch (_: InvalidParameterException) {
        throw GrantRefused(Ed25519GrantVerifier.INVALID)
    }
}

/**
 * For the store's routes: reads the grant where the route takes it, checks
 * it for the route's action, and checks it names the upload or blob in the
 * path. The path id then equals a checked claim, so it is well formed.
 */
class RouteGrants(private val verifier: GrantVerifier, private val refusals: RefusalLog) {
    /** uploadStatus, uploadChunk, uploadAbort. */
    fun upload(request: HttpServletRequest, uploadId: String): UploadGrant =
        verified<UploadGrant>(request, GrantAction.UPLOAD, allowQuery = false).also { bound(it, it.uploadId == uploadId, UPLOAD) }

    fun complete(request: HttpServletRequest, uploadId: String): CompleteGrant =
        verified<CompleteGrant>(request, GrantAction.COMPLETE, allowQuery = false).also { bound(it, it.uploadId == uploadId, UPLOAD) }

    fun blobInfo(request: HttpServletRequest, blobId: String): ViewGrant =
        verified<ViewGrant>(request, GrantAction.VIEW, allowQuery = false).also { bound(it, it.blobId == blobId, FILE) }

    /** Media elements can't send headers, so renditions also take ?grant=. */
    fun rendition(request: HttpServletRequest, blobId: String): ViewGrant =
        verified<ViewGrant>(request, GrantAction.VIEW, allowQuery = true).also { bound(it, it.blobId == blobId, FILE) }

    fun blobDelete(request: HttpServletRequest, blobId: String): DeleteGrant =
        verified<DeleteGrant>(request, GrantAction.DELETE, allowQuery = false).also { bound(it, it.blobId == blobId, FILE) }

    private inline fun <reified T : GrantClaims> verified(request: HttpServletRequest, action: GrantAction, allowQuery: Boolean): T =
        verifier.verify(GrantTokens.fromRequest(request, allowQuery), action) as? T
            ?: throw GrantRefused(Ed25519GrantVerifier.DIFFERENT_ACTION)

    /** Logged without either id. */
    private fun bound(claims: GrantClaims, matches: Boolean, what: String) {
        if (!matches) {
            refusals.note(GrantProblem.OTHER_ID, "refused ${grantOf(claims.action)} for another $what than the path names.")
            throw GrantRefused("This grant is for a different $what.")
        }
    }

    private companion object {
        const val UPLOAD = "upload"
        const val FILE = "file"
    }
}

object StoreGrants {
    /**
     * Without ARCHIVE_GRANT_PUBLIC_KEY every grant is refused, and the log
     * says so. A key that is set but unusable, or the api's private key in the
     * store's env, stops the store at start-up (scripts/dev.sh never passes it on).
     */
    fun verifierFromEnv(settings: (String) -> String?, clock: Clock, refusals: RefusalLog = RefusalLog(clock)): GrantVerifier {
        check(Grants.pemFromEnv(settings(Grants.PRIVATE_KEY_ENV)) == null) {
            "${Grants.PRIVATE_KEY_ENV} is in the store's environment. Remove it: the store needs only ${Grants.PUBLIC_KEY_ENV}, " +
                "and the private key belongs to the api."
        }
        val pem = Grants.pemFromEnv(settings(Grants.PUBLIC_KEY_ENV))
        if (pem == null) {
            LoggerFactory.getLogger(StoreGrants::class.java)
                .info("Archive store: no {}, so every grant is refused and nothing can be viewed or uploaded.", Grants.PUBLIC_KEY_ENV)
            return RefuseEveryGrant
        }
        return Ed25519GrantVerifier(GrantChecker(GrantKeys.publicKey(pem)), clock, refusals)
    }
}

@Configuration(proxyBeanMethods = false)
class GrantsConfig {
    @Bean
    fun grantRefusals(clock: Clock) = RefusalLog(clock)

    @Bean
    fun grantVerifier(environment: Environment, clock: Clock, refusals: RefusalLog): GrantVerifier =
        StoreGrants.verifierFromEnv({ environment.getProperty(it) }, clock, refusals)

    @Bean
    fun routeGrants(verifier: GrantVerifier, refusals: RefusalLog) = RouteGrants(verifier, refusals)
}
