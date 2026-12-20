package archive.api.auth

import archive.api.contract.ErrorCode
import archive.api.http.ApiException
import archive.api.http.QueryParams
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64

/**
 * The sign-in routes (SignInRoutes.PUBLIC_PATHS), always served; what they do
 * is picked at start (SignIn). Without OIDC, start and callback send the
 * browser to /#sign-in=unavailable and sign-out clears the cookies.
 *
 * - start: a new state, nonce and PKCE verifier, sealed in the sign-in state
 *   cookie for 10 minutes, then the provider's authorize endpoint (S256).
 * - callback: the state cookie is cleared whatever happens. iss must be the
 *   issuer and state the sealed one; the code is swapped (with the verifier)
 *   and the ID token checked (IdToken); its claims make the account
 *   (Oidc.accountFrom), and the session cookie is set. Any failure sends the
 *   browser to /#sign-in=failed with no session.
 * - sign-out (a POST, so the Origin check applies): revokes the session's
 *   refresh token at the provider, which ends its token family there, and
 *   clears both cookies whatever the provider answers. The provider's own
 *   session stays.
 */
@RestController
class SignInController(private val signIn: SignIn, private val clock: Clock) {
    private val log = LoggerFactory.getLogger(SignInController::class.java)

    @GetMapping(SignInRoutes.START)
    fun start(response: HttpServletResponse) {
        val oidc = signIn.oidc ?: return seeOther(response, UNAVAILABLE)
        val endpoints = try {
            oidc.provider.endpoints(OidcClient.CALL_TIMEOUT)
        } catch (error: ProviderException) {
            log.warn("Sign-in couldn't start: {}", error.message)
            throw ApiException(503, ErrorCode.SIGN_IN_UNAVAILABLE, "Sign-in isn't answering right now. Try again in a moment.")
        }
        val started = SignInState(random(), random(), random(), clock.instant().epochSecond)
        val query = listOf(
            "response_type" to "code",
            "client_id" to oidc.settings.clientId,
            "redirect_uri" to oidc.settings.redirectUrl,
            "scope" to SCOPE,
            "state" to started.state,
            "nonce" to started.nonce,
            "code_challenge" to challenge(started.verifier),
            "code_challenge_method" to "S256",
        ).joinToString("&") { (name, value) -> "$name=${encode(value)}" }
        response.addHeader(SET_COOKIE, oidc.set(oidc.state, oidc.state.seal(started.toJson()), OidcClient.STATE_MAX_AGE))
        response.status = 302
        response.setHeader("Location", "${endpoints.authorization}?$query")
    }

    @GetMapping(SignInRoutes.CALLBACK)
    fun callback(request: HttpServletRequest, response: HttpServletResponse) {
        val oidc = signIn.oidc ?: return seeOther(response, UNAVAILABLE)
        response.addHeader(SET_COOKIE, oidc.clear(oidc.state))
        val session = session(oidc, request, clock.instant()) ?: return seeOther(response, FAILED)
        val value = try {
            oidc.session.seal(session.toJson())
        } catch (_: IllegalStateException) {
            log.warn("Sign-in failed: the session cookie would be too long.")
            return seeOther(response, FAILED)
        }
        response.addHeader(SET_COOKIE, oidc.set(oidc.session, value, OidcClient.SESSION_MAX_AGE))
        seeOther(response, SIGNED_IN)
    }

    @PostMapping(SignInRoutes.SIGN_OUT)
    fun signOut(request: HttpServletRequest, response: HttpServletResponse) {
        val oidc = signIn.oidc
        if (oidc == null) {
            Cookies.clearAll().forEach { response.addHeader(SET_COOKIE, it) }
            response.status = 204
            return
        }
        response.addHeader(SET_COOKIE, oidc.clear(oidc.state))
        response.addHeader(SET_COOKIE, oidc.clear(oidc.session))
        val session = Cookies.values(request, oidc.session.name).singleOrNull()?.let { Session.from(oidc.session.open(it)) }
        if (session != null) {
            try {
                oidc.provider.revoke(session.refreshToken, OidcClient.CALL_TIMEOUT)
            } catch (error: ProviderException) {
                log.warn("Sign-out cleared the session, but the provider didn't revoke its tokens: {}", error.message)
            }
        }
        response.status = 204
    }

    /** The session the callback signs in, or null when any check fails. Only the provider's failures are logged. */
    private fun session(oidc: OidcClient, request: HttpServletRequest, now: Instant): Session? {
        val iss = QueryParams.one(request, "iss")
        val state = QueryParams.one(request, "state")
        val error = QueryParams.one(request, "error")
        val code = QueryParams.one(request, "code")
        val started = Cookies.values(request, oidc.state.name).singleOrNull()?.let { SignInState.from(oidc.state.open(it)) }
        if (started == null || !started.isLive(now) || iss != oidc.settings.issuer || state == null || !sameText(state, started.state)) {
            return null
        }
        if (error != null) {
            if (error in ProviderClient.OAUTH_ERRORS && error != "access_denied") {
                log.warn("Sign-in failed: the provider sent back {}.", error)
            }
            return null
        }
        if (code == null || !ProviderClient.isToken(code)) {
            return null
        }
        val tokens = try {
            oidc.provider.exchangeCode(code, started.verifier, OidcClient.CALL_TIMEOUT)
        } catch (failure: ProviderException) {
            return failed(failure)
        }
        val claims = try {
            IdToken.verify(tokens.idToken ?: return null, { oidc.provider.key(it, OidcClient.CALL_TIMEOUT) }, oidc.settings.issuer, oidc.settings.clientId, started.nonce, now)
        } catch (failure: ProviderException) {
            return failed(failure)
        } catch (refusal: IdTokenRefusal) {
            log.warn("Sign-in refused the provider's ID token: {}.", refusal.detail)
            return null
        }
        val account = Oidc.accountFrom(OidcClient.claims(claims))
        if (account == null) {
            log.warn("Sign-in refused the provider's claims: sub, email, a verified email or the role is missing or doesn't fit.")
            return null
        }
        return Session(account.sub, account.email, account.role, tokens.refreshToken, now.epochSecond, now.epochSecond)
    }

    /** A refused code (used, expired, another client's) is the caller's; anything else is the provider's or the setup's, and logged. */
    private fun failed(failure: ProviderException): Session? {
        if (!failure.tokenRefused) {
            log.warn("Sign-in failed: {}", failure.message)
        }
        return null
    }

    private fun seeOther(response: HttpServletResponse, location: String) {
        response.status = 303
        response.setHeader("Location", location)
    }

    companion object {
        const val SIGNED_IN = "/"
        const val FAILED = "/#sign-in=failed"
        const val UNAVAILABLE = "/#sign-in=unavailable"
        const val SCOPE = "openid email"

        private const val SET_COOKIE = "Set-Cookie"
        private val random = SecureRandom()
        private val base64url = Base64.getUrlEncoder().withoutPadding()

        /** 32 random bytes, base64url: 43 characters, a PKCE verifier's least. */
        private fun random(): String = base64url.encodeToString(ByteArray(32).also(random::nextBytes))

        private fun challenge(verifier: String): String = base64url.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        /** Only unreserved characters stay as they are; a space is %20. */
        private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20").replace("*", "%2A").replace("%7E", "~")
    }
}
