package archive.api.auth

import archive.api.contract.Account
import jakarta.servlet.http.HttpServletRequest

/**
 * Who is calling. Whether Archive admits that account is AccessPolicy.admits, not this.
 * cookies: Set-Cookie values the answer carries, whatever it is (a session read again, a cleared one).
 */
sealed interface Resolution {
    val cookies: List<String>

    data class SignedIn(val account: Account, override val cookies: List<String> = emptyList()) : Resolution {
        override fun toString() = "SignedIn(account=$account, cookies=${cookies.size})"
    }

    data class Refused(val reason: Refusal, override val cookies: List<String> = emptyList()) : Resolution {
        override fun toString() = "Refused(reason=$reason, cookies=${cookies.size})"
    }
}

/**
 * NOT_LOOPBACK: local sign-in is on, but the request didn't come straight from this machine.
 * SESSION_ENDED: the session cookie is bad or past its 24 hours, or reading the role again said no.
 */
enum class Refusal { NOT_CONFIGURED, NO_CREDENTIALS, NOT_LOOPBACK, SESSION_ENDED }

/**
 * The one sign-in seam, picked in AuthConfig: refuse everyone
 * (RefuseEveryone), the fail-closed local sign-in (DevAccountResolver,
 * ARCHIVE_DEV_ACCOUNT on a loopback listener only), or the OpenID Connect
 * client of app.gahyki.com (OidcResolver; Oidc.kt).
 */
fun interface AccountResolver {
    fun resolve(request: HttpServletRequest): Resolution
}

object RefuseEveryone : AccountResolver {
    override fun resolve(request: HttpServletRequest) = Resolution.Refused(Refusal.NOT_CONFIGURED)
}

/** Routes that must work before anyone is signed in: SignInController's. */
object SignInRoutes {
    const val START = "/api/auth/sign-in"

    /** Where the provider sends the browser back; ARCHIVE_OIDC_REDIRECT_URL's path. */
    const val CALLBACK = "/api/auth/callback"

    const val SIGN_OUT = "/api/auth/sign-out"

    val PUBLIC_PATHS: List<String> = listOf(START, CALLBACK, SIGN_OUT)
}
