package archive.api.auth

import archive.api.contract.Account
import archive.api.contract.Role
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Who is calling, from the sealed session cookie the callback set. A role
 * read less than 5 minutes ago is taken as it is. Otherwise the role is read
 * again before answering: the refresh grant, then userinfo with the new
 * access token, which must name the same sub. A clear no (invalid_grant,
 * userinfo refused, another sub, claims accountFrom refuses, a member role)
 * ends the session at once; no answer, a timeout, a 5xx or a 429 gets one
 * more try (one for the whole read, refresh and userinfo together), all
 * within 10 s, then ends it too. Every failed call is logged but a refused
 * refresh token (invalid_grant). A session read again carries a new cookie
 * (the new refresh token, the time of this read). Parallel requests with the
 * same cookie share one read on this instance. The sign-in routes never read
 * again: sign-out revokes the token the cookie holds. An ended or bad
 * session is refused, and its cookie cleared.
 */
class OidcResolver(
    private val client: OidcClient,
    private val clock: Clock,
    private val budget: Duration = BUDGET,
    private val callTimeout: Duration = OidcClient.CALL_TIMEOUT,
    private val log: (String) -> Unit = { logger.warn(it) },
) : AccountResolver {
    private val flights = ConcurrentHashMap<String, Flight>()

    override fun resolve(request: HttpServletRequest): Resolution {
        if (request.servletPath in SignInRoutes.PUBLIC_PATHS) {
            return Resolution.Refused(Refusal.NO_CREDENTIALS)
        }
        val values = Cookies.values(request, client.session.name)
        if (values.isEmpty()) {
            return Resolution.Refused(Refusal.NO_CREDENTIALS)
        }
        val session = Session.from(client.session.open(values.singleOrNull())) ?: return ended()
        val now = clock.instant()
        val account = AccountRules.account(session.sub, session.email, session.role)
        if (account == null || session.hasEnded(now)) {
            return ended()
        }
        if (session.isRoleFresh(now)) {
            return Resolution.SignedIn(account)
        }
        return when (val outcome = readAgain(session, now)) {
            is Outcome.Renewed -> Resolution.SignedIn(outcome.account, listOf(client.set(client.session, outcome.value, outcome.session.maxAge(now))))
            Outcome.Ended -> ended()
        }
    }

    private fun ended() = Resolution.Refused(Refusal.SESSION_ENDED, listOf(client.clear(client.session)))

    /** How many reads' outcomes this instance holds now. */
    internal fun readsKept(): Int = flights.size

    private fun readAgain(session: Session, now: Instant): Outcome {
        flights.values.removeIf { it.isOld(now) }
        val mine = Flight(now)
        val flight = flights.compute(key(session.refreshToken)) { _, old -> if (old != null && !old.isOld(now)) old else mine }!!
        if (flight !== mine) {
            return flight.await(budget)
        }
        var outcome: Outcome = Outcome.Ended
        try {
            outcome = read(session)
        } finally {
            mine.finish(outcome, clock.instant())
        }
        return outcome
    }

    private fun read(session: Session): Outcome {
        val end = System.nanoTime() + budget.toNanos()
        var retried = false
        fun <T> call(block: (Duration) -> T): T {
            while (true) {
                val left = end - System.nanoTime()
                if (left <= 0) {
                    throw ProviderException("The provider did not answer in time.", transient = true)
                }
                try {
                    return block(minOf(Duration.ofNanos(left), callTimeout))
                } catch (error: ProviderException) {
                    if (!error.transient || retried) {
                        throw error
                    }
                    retried = true
                }
            }
        }
        return try {
            val tokens = call { client.provider.refresh(session.refreshToken, it) }
            val userinfo = call { client.provider.userinfo(tokens.accessToken, it) }
            val account = Oidc.accountFrom(OidcClient.claims(userinfo))
            if (account == null || account.sub != session.sub || account.role == Role.MEMBER) {
                return Outcome.Ended
            }
            val renewed = Session(account.sub, account.email, account.role, tokens.refreshToken, session.signedInAt, clock.instant().epochSecond)
            Outcome.Renewed(account, renewed, client.session.seal(renewed.toJson()))
        } catch (error: ProviderException) {
            if (!error.tokenRefused) {
                log("A session ended because reading its role again failed: ${error.message}")
            }
            Outcome.Ended
        } catch (_: IllegalStateException) {
            log("A session ended because its cookie would be too long.")
            Outcome.Ended
        }
    }

    private sealed interface Outcome {
        class Renewed(val account: Account, val session: Session, val value: String) : Outcome

        data object Ended : Outcome
    }

    /** One read of a session's role; requests with the same cookie that come while it runs, or soon after, take its outcome. */
    private class Flight(private val startedAt: Instant) {
        private val outcome = CompletableFuture<Outcome>()

        @Volatile
        private var finishedAt: Instant? = null

        fun finish(result: Outcome, at: Instant) {
            finishedAt = at
            outcome.complete(result)
        }

        fun await(budget: Duration): Outcome = try {
            outcome.get(budget.toNanos(), TimeUnit.NANOSECONDS)
        } catch (_: Exception) {
            Outcome.Ended
        }

        fun isOld(now: Instant): Boolean {
            val done = finishedAt ?: return false
            return now.isBefore(startedAt) || !now.isBefore(done.plus(SHARED_FOR))
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(OidcResolver::class.java)

        /** The whole read, a retry included (D6). */
        val BUDGET: Duration = Duration.ofSeconds(10)

        /** Requests already on their way with the old cookie when a read ends take its outcome for this long. */
        val SHARED_FOR: Duration = Duration.ofSeconds(30)

        private fun key(refreshToken: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(refreshToken.toByteArray(Charsets.UTF_8)))
    }
}
