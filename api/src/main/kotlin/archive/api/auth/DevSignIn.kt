package archive.api.auth

import archive.api.config.EnvValues
import archive.api.contract.Account
import archive.api.contract.Role
import jakarta.servlet.http.HttpServletRequest
import org.apache.catalina.Globals
import java.net.InetAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Local sign-in as one account: ARCHIVE_DEV_ACCOUNT=email:role. Unset, every request is refused. */
object DevAccounts {
    const val ENV = "ARCHIVE_DEV_ACCOUNT"

    private const val SUB_PREFIX = "dev:"

    /** The email lower-cased, sub "dev:<email>". Anything else stops the api; the message names the variable, not its value. */
    fun parse(value: String): Account {
        val colon = value.lastIndexOf(':')
        val role = Role.fromWire(value.substring(colon + 1).trim())
        require(colon >= 0 && role != null) {
            "$ENV must be email:role, with role one of ${Role.entries.joinToString { it.wire }}."
        }
        val email = value.substring(0, colon).trim().lowercase(Locale.ROOT)
        return requireNotNull(AccountRules.account(SUB_PREFIX + email, email, role)) {
            "$ENV must start with an email address, like owner@example.com:owner."
        }
    }
}

/**
 * Signs in every request straight from this machine as one account. Only
 * for an api that listens on loopback (AccountResolvers checks). The first
 * refusal is logged with its kind, never what the request sent.
 */
class DevAccountResolver(private val account: Account, private val log: (String) -> Unit) : AccountResolver {
    private val logged = AtomicBoolean(false)

    override fun resolve(request: HttpServletRequest): Resolution {
        val cause = LocalRequests.notDirectBecause(request) ?: return Resolution.SignedIn(account)
        if (logged.compareAndSet(false, true)) {
            log("Local sign-in refused a request because $cause. It admits only browsers on this machine. (Logged once.)")
        }
        return Resolution.Refused(Refusal.NOT_LOOPBACK)
    }
}

/**
 * Straight from this machine: a loopback peer that Tomcat didn't take from
 * forwarded headers, no header a proxy or tunnel adds (Vite's /api proxy
 * connects from loopback, so vite.config.ts adds X-Forwarded-For to requests
 * from other machines), and one loopback Host, so a DNS-rebound page from
 * another site gets nothing. A plain TCP forward shows none of these signs
 * and its client picks the Host: never forward the web or api port while
 * ARCHIVE_DEV_ACCOUNT is set.
 */
object LocalRequests {
    private val PROXY_HEADERS = setOf("forwarded", "via", "x-real-ip", "cf-connecting-ip", "true-client-ip", "x-client-ip")
    private val HOST = Regex("^(\\[[^\\]]*\\]|[^:]*)(?::\\d{1,5})?$")

    /** Why the request didn't come straight from this machine, in fixed words (never what it sent); null when it did. */
    fun notDirectBecause(request: HttpServletRequest): String? {
        if (request.getAttribute(Globals.REQUEST_FORWARDED_ATTRIBUTE) != null) {
            return "the server took its address from forwarded headers (Tomcat's RemoteIpValve)"
        }
        if (!isLoopbackAddress(request.remoteAddr)) {
            return "it came from another machine"
        }
        if (request.headerNames.toList().map { it.lowercase(Locale.ROOT) }.any { it in PROXY_HEADERS || it.startsWith("x-forwarded-") }) {
            return "it carries a header a proxy or tunnel adds"
        }
        val host = request.getHeaders("Host").toList().singleOrNull()?.let { HOST.matchEntire(it)?.groupValues?.get(1) }
        if (!EnvValues.isLoopbackHost(host)) {
            return "its Host isn't a loopback name"
        }
        return null
    }

    /** A literal address only: no name lookups for what a client sent. */
    private fun isLoopbackAddress(address: String?): Boolean =
        !address.isNullOrEmpty() && runCatching { InetAddress.ofLiteral(address).isLoopbackAddress }.getOrDefault(false)
}
