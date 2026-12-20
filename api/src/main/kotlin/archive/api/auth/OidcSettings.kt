package archive.api.auth

import archive.api.config.EnvValues
import archive.api.config.Settings
import java.net.URI
import java.util.Base64

/**
 * The OpenID Connect client's settings. With ARCHIVE_OIDC_ISSUER unset there
 * are none (read gives null), and none of the other four may be set. With it
 * set, all five are needed. Anything missing or bad stops the api with a
 * message naming the variable, never its value. Blank counts as unset.
 */
class OidcSettings(
    /** Compared exactly with the discovery document's issuer, the ID token's iss and the callback's iss. */
    val issuer: String,
    val clientId: String,
    val clientSecret: String,
    val redirectUrl: String,
    /** 32 or more random bytes; SealedCookie makes its keys from them. */
    val sessionSecret: ByteArray,
) {
    /** The redirect URL's scheme, never the request's, decides Secure and the __Host- prefix. */
    val secureCookies: Boolean = redirectUrl.startsWith("https://")

    val stateCookie: String = cookieName(STATE_COOKIE, secureCookies)

    val sessionCookie: String = cookieName(SESSION_COOKIE, secureCookies)

    override fun toString(): String = "OidcSettings(issuer=$issuer, clientId=$clientId, redirectUrl=$redirectUrl)"

    companion object {
        const val ISSUER_ENV = "ARCHIVE_OIDC_ISSUER"
        const val CLIENT_ID_ENV = "ARCHIVE_OIDC_CLIENT_ID"
        const val CLIENT_SECRET_ENV = "ARCHIVE_OIDC_CLIENT_SECRET"
        const val REDIRECT_URL_ENV = "ARCHIVE_OIDC_REDIRECT_URL"
        const val SESSION_SECRET_ENV = "ARCHIVE_SESSION_SECRET"

        /** The four that need the issuer. */
        val WITH_ISSUER = listOf(CLIENT_ID_ENV, CLIENT_SECRET_ENV, REDIRECT_URL_ENV, SESSION_SECRET_ENV)

        const val MIN_SESSION_SECRET_BYTES = 32

        const val STATE_COOKIE = "archive-signin"
        const val SESSION_COOKIE = "archive-session"

        /** Over https the browser holds the cookie for this host alone: __Host-, Secure, Path=/ and no Domain. */
        fun cookieName(name: String, secure: Boolean): String = if (secure) "__Host-$name" else name

        private val CLIENT_ID = Regex("^[a-z][a-z0-9-]{0,31}$")
        private val CLIENT_SECRET = Regex("^[A-Za-z0-9_-]{43,}$")
        private val BASE64 = Regex("^[A-Za-z0-9+/]+={0,2}$")
        private val BASE64URL = Regex("^[A-Za-z0-9_-]+={0,2}$")

        /** webOrigins: ARCHIVE_WEB_ORIGINS, which must hold the redirect URL's origin. */
        fun read(settings: Settings, webOrigins: List<String>): OidcSettings? {
            val value = { name: String -> settings.get(name)?.trim()?.ifEmpty { null } }
            val issuer = value(ISSUER_ENV)
            if (issuer == null) {
                val stray = WITH_ISSUER.filter { value(it) != null }
                require(stray.isEmpty()) {
                    "${stray.joinToString()} ${if (stray.size == 1) "is" else "are"} set, but $ISSUER_ENV isn't. Set it too, or unset them."
                }
                return null
            }
            val needed = { name: String -> requireNotNull(value(name)) { "$name must be set when $ISSUER_ENV is." } }
            require(isAllowedUrl(issuer)) {
                "$ISSUER_ENV must be an https URL with no query or fragment (http only on a loopback or .localhost host), " +
                    "like https://app.gahyki.com/api/oauth2."
            }
            val clientId = needed(CLIENT_ID_ENV)
            require(CLIENT_ID.matches(clientId)) {
                "$CLIENT_ID_ENV must be 1 to 32 lower-case letters, digits and hyphens, starting with a letter."
            }
            val clientSecret = needed(CLIENT_SECRET_ENV)
            require(CLIENT_SECRET.matches(clientSecret)) {
                "$CLIENT_SECRET_ENV must be 43 or more base64url characters (A-Z, a-z, 0-9, - and _)."
            }
            val redirectUrl = needed(REDIRECT_URL_ENV)
            require(isAllowedUrl(redirectUrl) && URI(redirectUrl).rawPath == SignInRoutes.CALLBACK) {
                "$REDIRECT_URL_ENV must be the web's origin followed by ${SignInRoutes.CALLBACK}, with no query or fragment: " +
                    "https, or http only on a loopback or .localhost host."
            }
            require(URI(redirectUrl).let { "${it.scheme}://${it.rawAuthority}" } in webOrigins) {
                "$REDIRECT_URL_ENV must be on one of the origins in ARCHIVE_WEB_ORIGINS."
            }
            val sessionSecret = requireNotNull(decodeSecret(needed(SESSION_SECRET_ENV))) {
                "$SESSION_SECRET_ENV must be base64 or base64url of $MIN_SESSION_SECRET_BYTES or more random bytes."
            }
            require(!sessionSecret.contentEquals(decodeSecret(clientSecret))) {
                "$SESSION_SECRET_ENV must differ from $CLIENT_SECRET_ENV."
            }
            return OidcSettings(issuer, clientId, clientSecret, redirectUrl, sessionSecret)
        }

        /** Visible ASCII, absolute, no user info, query or fragment; https, or http on a loopback or *.localhost host. */
        private fun isAllowedUrl(value: String): Boolean {
            if (!value.all { it in '!'..'~' }) {
                return false
            }
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            val host = uri.host ?: return false
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                return false
            }
            return uri.scheme == "https" || (uri.scheme == "http" && isLocalHost(host))
        }

        fun isLocalHost(host: String): Boolean = EnvValues.isLoopbackHost(host) || host.lowercase().endsWith(".localhost")

        private fun decodeSecret(value: String): ByteArray? {
            val decoder = when {
                BASE64.matches(value) -> Base64.getDecoder()
                BASE64URL.matches(value) -> Base64.getUrlDecoder()
                else -> return null
            }
            return runCatching { decoder.decode(value) }.getOrNull()?.takeIf { it.size >= MIN_SESSION_SECRET_BYTES }
        }
    }
}
