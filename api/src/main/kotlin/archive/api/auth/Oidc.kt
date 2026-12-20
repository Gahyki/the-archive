package archive.api.auth

import archive.api.contract.Account
import archive.api.contract.Role

/**
 * Sign-in from app.gahyki.com, an OpenID Connect provider, with the api as
 * its client (a confidential one: client_secret_basic, the code flow with
 * PKCE S256, RS256 ID tokens).
 *
 * - env: OidcSettings, read by AccountResolvers.pick, which gives the
 *   OidcResolver when ARCHIVE_OIDC_ISSUER is set.
 * - routes: SignInController (start, callback, sign-out), in
 *   SignInRoutes.PUBLIC_PATHS.
 * - cookies (OidcClient): the sign-in state for 10 minutes, then the session
 *   (sub, email, role, the refresh token, when it began and when the role was
 *   read), both sealed (SealedCookie). Sessions end after 24 hours.
 * - OidcResolver reads the role again once it is 5 minutes old, so an account
 *   that lapses, signs out at app.gahyki.com or is removed loses Archive
 *   within 5 minutes. Members get a session, then 403 from
 *   AccessPolicy.admits, until that read ends it.
 * - access uses only sub and role; email is shown (as the uploader), never
 *   checked, and only a verified one is taken.
 * - CSRF: every POST, sign-out too, needs the Origin check; the only GETs
 *   that change anything are start and callback, and the callback signs in
 *   only with the state its state cookie holds.
 */
object Oidc {
    /** The ID token (or userinfo) claim that carries TheWeb's role: owner, premium or member. */
    const val ROLE_CLAIM = "role"

    /** The account in verified claims; null when a claim is missing or doesn't fit, the email isn't verified, or the role is unknown. */
    fun accountFrom(claims: Any?): Account? {
        if (claims !is Map<*, *>) {
            return null
        }
        val sub = claims["sub"] as? String
        val email = claims["email"] as? String
        val role = (claims[ROLE_CLAIM] as? String)?.let(Role::fromWire)
        if (sub == null || email == null || role == null || claims["email_verified"] != true) {
            return null
        }
        return AccountRules.account(sub, email, role)
    }
}
