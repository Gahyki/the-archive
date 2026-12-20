package archive.api.auth

import archive.api.contract.Role
import jakarta.servlet.http.HttpServletRequest
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.Instant

/**
 * The OpenID Connect client's run-time parts, shared by SignInController and
 * OidcResolver: the settings, one provider client (so one copy of the
 * discovery document and keys) and the two sealed cookies, each with its
 * own key.
 */
class OidcClient(val settings: OidcSettings, val provider: ProviderClient) {
    val state = SealedCookie(settings.sessionSecret, "state", settings.stateCookie)
    val session = SealedCookie(settings.sessionSecret, "session", settings.sessionCookie)

    fun set(cookie: SealedCookie, value: String, maxAge: Duration): String = Cookies.header(cookie.name, value, maxAge.seconds, settings.secureCookies)

    fun clear(cookie: SealedCookie): String = Cookies.header(cookie.name, "", 0, settings.secureCookies)

    companion object {
        val STATE_MAX_AGE: Duration = Duration.ofMinutes(10)
        val SESSION_MAX_AGE: Duration = Duration.ofHours(24)

        /** How long a role read from the provider is taken as it is. */
        val ROLE_FRESH_FOR: Duration = Duration.ofMinutes(5)

        /** Each call to the provider, at sign-in and when the role is read again. */
        val CALL_TIMEOUT: Duration = Duration.ofSeconds(5)

        /** Verified claims (or userinfo) as the Map Oidc.accountFrom reads: text and true/false as they are. */
        fun claims(node: ObjectNode): Map<String, Any?> = node.properties().associate { (name, value) ->
            name to when {
                value.isString -> value.stringValue()
                value.isBoolean -> value.booleanValue()
                else -> value
            }
        }
    }
}

/** The api's two cookies: HttpOnly, SameSite=Lax, Path=/ and no Domain; Secure (with the __Host- names) when sign-in runs over https. */
object Cookies {
    fun header(name: String, value: String, maxAgeSeconds: Long, secure: Boolean): String =
        "$name=$value; Max-Age=$maxAgeSeconds; Path=/; HttpOnly; SameSite=Lax" + if (secure) "; Secure" else ""

    /** Without OIDC settings the names in use aren't known: both spellings of both cookies. */
    fun clearAll(): List<String> = listOf(true, false).flatMap { secure ->
        listOf(OidcSettings.STATE_COOKIE, OidcSettings.SESSION_COOKIE).map { name -> header(OidcSettings.cookieName(name, secure), "", 0, secure) }
    }

    /** The values the request carries under this name, as sent. */
    fun values(request: HttpServletRequest, name: String): List<String> = request.cookies.orEmpty().filter { it.name == name }.map { it.value }
}

/**
 * What the session cookie holds, as a JSON tree (no class Jackson reflects
 * on, for the native image). Times are epoch seconds. toString shows no token.
 */
class Session(
    val sub: String,
    val email: String,
    val role: Role,
    val refreshToken: String,
    val signedInAt: Long,
    val roleReadAt: Long,
) {
    /** 24 hours after sign-in, whatever happens in between. */
    fun hasEnded(now: Instant): Boolean = now.epochSecond >= signedInAt + OidcClient.SESSION_MAX_AGE.seconds

    /** Read less than 5 minutes ago. A time ahead of the clock (it moved back) is not fresh. */
    fun isRoleFresh(now: Instant): Boolean = now.epochSecond >= roleReadAt && now.epochSecond < roleReadAt + OidcClient.ROLE_FRESH_FOR.seconds

    /** Until the 24 hours are up. */
    fun maxAge(now: Instant): Duration = Duration.ofSeconds(maxOf(1, signedInAt + OidcClient.SESSION_MAX_AGE.seconds - now.epochSecond))

    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put("sub", sub)
        .put("email", email)
        .put("role", role.wire)
        .put("rt", refreshToken)
        .put("signedInAt", signedInAt)
        .put("roleReadAt", roleReadAt)

    override fun toString() = "Session(sub=$sub, role=${role.wire}, signedInAt=$signedInAt, roleReadAt=$roleReadAt)"

    companion object {
        fun from(node: ObjectNode?): Session? {
            node ?: return null
            val role = node.text("role")?.let(Role::fromWire) ?: return null
            return Session(
                node.text("sub") ?: return null,
                node.text("email") ?: return null,
                role,
                node.text("rt")?.takeIf(ProviderClient::isToken) ?: return null,
                node.seconds("signedInAt") ?: return null,
                node.seconds("roleReadAt") ?: return null,
            )
        }
    }
}

/** What the sign-in state cookie holds between start and callback. toString shows none of it. */
class SignInState(val state: String, val nonce: String, val verifier: String, val startedAt: Long) {
    /** Started less than 10 minutes ago, and not ahead of the clock by more than a minute. */
    fun isLive(now: Instant): Boolean =
        now.epochSecond < startedAt + OidcClient.STATE_MAX_AGE.seconds && startedAt <= now.epochSecond + IdToken.CLOCK_SKEW_SECONDS

    fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode()
        .put("state", state)
        .put("nonce", nonce)
        .put("verifier", verifier)
        .put("startedAt", startedAt)

    override fun toString() = "SignInState(startedAt=$startedAt)"

    companion object {
        fun from(node: ObjectNode?): SignInState? {
            node ?: return null
            return SignInState(
                node.text("state") ?: return null,
                node.text("nonce") ?: return null,
                node.text("verifier") ?: return null,
                node.seconds("startedAt") ?: return null,
            )
        }
    }
}

private fun JsonNode.seconds(name: String): Long? = get(name)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.asLong()
