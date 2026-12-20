package archive.api.auth

import archive.api.config.Settings
import archive.api.contract.Account
import archive.api.contract.Role
import org.springframework.mock.web.MockHttpServletRequest
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DevSignInTest {
    private val owner = Account("dev:owner@example.com", "owner@example.com", Role.OWNER)

    private fun request(host: String? = "127.0.0.1:4301", peer: String = "127.0.0.1", vararg headers: Pair<String, String>) =
        MockHttpServletRequest("GET", "/api/me").apply {
            remoteAddr = peer
            host?.let { addHeader("Host", it) }
            headers.forEach { (name, value) -> addHeader(name, value) }
        }

    private class Picked(val resolver: AccountResolver, val logs: List<String>)

    private fun pick(env: Map<String, String>, bindHost: String, forwardedHeadersTrusted: Boolean = false): Picked {
        val logs = mutableListOf<String>()
        val signIn = AccountResolvers.pick(Settings(env::get), bindHost, forwardedHeadersTrusted, listOf("http://127.0.0.1:4300")) { logs += it }
        assertNull(signIn.oidc)
        return Picked(signIn.resolver, logs)
    }

    @Test
    fun `the account is email-colon-role, the email lower-cased, with a stable dev sub`() {
        assertEquals(owner, DevAccounts.parse("Owner@Example.com:owner"))
        assertEquals(Role.PREMIUM, DevAccounts.parse(" premium@example.com : premium ").role)
        assertEquals(Role.MEMBER, DevAccounts.parse("member@example.com:member").role)
    }

    @Test
    fun `anything else stops the api with a message naming the variable, never the value`() {
        for (bad in listOf("owner@example.com", "owner@example.com:", "owner@example.com:admin", "owner@example.com:Owner")) {
            val error = assertFailsWith<IllegalArgumentException>(bad) { DevAccounts.parse(bad) }
            assertTrue(error.message.orEmpty().startsWith("ARCHIVE_DEV_ACCOUNT must be email:role"), bad)
        }
        val notEmails = listOf(":owner", "owner:owner", "not an email:owner", "a@b:owner", "a%b@example.com:owner")
        for (bad in notEmails + "${"a".repeat(250)}@example.com:owner") {
            val error = assertFailsWith<IllegalArgumentException>(bad) { DevAccounts.parse(bad) }
            assertTrue(error.message.orEmpty().startsWith("ARCHIVE_DEV_ACCOUNT must start with an email address"), bad)
        }
    }

    @Test
    fun `without ARCHIVE_DEV_ACCOUNT every request is refused, quietly`() {
        for (env in listOf(emptyMap(), mapOf("ARCHIVE_DEV_ACCOUNT" to ""), mapOf("ARCHIVE_DEV_ACCOUNT" to "   "))) {
            val picked = pick(env, "127.0.0.1")
            assertSame(RefuseEveryone, picked.resolver)
            assertEquals(Resolution.Refused(Refusal.NOT_CONFIGURED), picked.resolver.resolve(request()))
            assertEquals(emptyList(), picked.logs)
        }
    }

    @Test
    fun `profile names never turn local sign-in on or off`() {
        for (profile in listOf("dev", "test", "local", "prod")) {
            val profiles = mapOf("spring.profiles.active" to profile, "SPRING_PROFILES_ACTIVE" to profile)
            assertSame(RefuseEveryone, pick(profiles, "127.0.0.1").resolver, profile)
            val on = pick(profiles + ("ARCHIVE_DEV_ACCOUNT" to "owner@example.com:owner"), "127.0.0.1").resolver
            assertEquals(Resolution.SignedIn(owner), on.resolve(request()), profile)
        }
    }

    @Test
    fun `an api not on loopback ignores ARCHIVE_DEV_ACCOUNT, says so, and refuses everyone`() {
        for (bindHost in listOf("", "0.0.0.0", "::", "192.0.2.10", "archive.example", "127.0.0.1.example.com")) {
            val picked = pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "owner@example.com:owner"), bindHost)
            assertSame(RefuseEveryone, picked.resolver, bindHost)
            assertTrue(picked.logs.single().startsWith("ARCHIVE_DEV_ACCOUNT is ignored because the api doesn't listen on loopback"))
        }
    }

    @Test
    fun `a server that takes callers' addresses from forwarded headers gets no local sign-in`() {
        val picked = pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "owner@example.com:owner"), "127.0.0.1", forwardedHeadersTrusted = true)
        assertSame(RefuseEveryone, picked.resolver)
        assertTrue("forwarded headers" in picked.logs.single())
    }

    @Test
    fun `off loopback even a malformed value only refuses, on loopback it stops the api`() {
        assertSame(RefuseEveryone, pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "nonsense"), "0.0.0.0").resolver)
        val error = assertFailsWith<IllegalArgumentException> { pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "nonsense"), "127.0.0.1") }
        assertTrue("ARCHIVE_DEV_ACCOUNT" in error.message.orEmpty())
        assertFalse("nonsense" in error.message.orEmpty())
    }

    @Test
    fun `a loopback name counts only when every address it stands for is loopback`() {
        val loopback = InetAddress.getLoopbackAddress()
        val lan = InetAddress.ofLiteral("192.0.2.10")
        assertTrue(AccountResolvers.isLoopbackBind("localhost") { arrayOf(loopback) })
        assertTrue(AccountResolvers.isLoopbackBind("[::1]") { assertEquals("::1", it); arrayOf(InetAddress.ofLiteral(it)) })
        for ((what, addresses) in listOf<Pair<String, (String) -> Array<InetAddress>>>(
            "one LAN address" to { arrayOf(lan) },
            "loopback and a LAN address" to { arrayOf(loopback, lan) },
            "no address" to { emptyArray() },
            "a failed lookup" to { throw UnknownHostException() },
        )) {
            assertFalse(AccountResolvers.isLoopbackBind("localhost", addresses), what)
        }
        assertFalse(AccountResolvers.isLoopbackBind("0.0.0.0") { arrayOf(loopback) })
    }

    @Test
    fun `on loopback it signs in as the configured account and says so`() {
        for (bindHost in listOf("127.0.0.1", "localhost", "::1", "127.0.0.2")) {
            val picked = pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "premium@example.com:premium"), bindHost)
            assertIs<DevAccountResolver>(picked.resolver, bindHost)
            assertEquals(
                Resolution.SignedIn(Account("dev:premium@example.com", "premium@example.com", Role.PREMIUM)),
                picked.resolver.resolve(request()),
            )
            assertTrue("premium@example.com (premium)" in picked.logs.joinToString("\n"))
        }
    }

    private val dev = DevAccountResolver(owner) {}

    @Test
    fun `loopback peers with a loopback Host get in`() {
        for (host in listOf("127.0.0.1:4301", "127.0.0.1", "localhost:4300", "LOCALHOST:4300", "[::1]:4301", "127.1.2.3:80")) {
            assertEquals(Resolution.SignedIn(owner), dev.resolve(request(host)), host)
        }
        for (peer in listOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "127.9.9.9")) {
            assertEquals(Resolution.SignedIn(owner), dev.resolve(request(peer = peer)), peer)
        }
    }

    @Test
    fun `a peer that isn't loopback is refused`() {
        for (peer in listOf("192.0.2.20", "198.51.100.1", "::ffff:192.0.2.20", "2001:db8::1", "", "localhost", "not an address")) {
            assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), dev.resolve(request(peer = peer)), peer)
        }
    }

    @Test
    fun `a Host that isn't loopback is refused, as from a DNS-rebound page`() {
        for (host in listOf(
            null,
            "",
            "evil.example",
            "evil.example:4301",
            "127.0.0.1.evil.example",
            "localhost.evil.example:4301",
            "evil.example@127.0.0.1",
            "127.0.0.1:4301/x",
            "[::1",
            "0.0.0.0:4301",
            "127.0.0.1:99999999",
        )) {
            assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), dev.resolve(request(host)), host.toString())
        }
        val twoHosts = request().apply { addHeader("Host", "evil.example") }
        assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), dev.resolve(twoHosts))
    }

    @Test
    fun `a request through a proxy or tunnel is refused`() {
        for (name in listOf(
            "Forwarded",
            "X-Forwarded-For",
            "x-forwarded-host",
            "X-Forwarded-Proto",
            "X-Forwarded-Port",
            "X-Forwarded-Server",
            "X-Real-IP",
            "CF-Connecting-IP",
            "True-Client-IP",
            "X-Client-IP",
            "Via",
        )) {
            assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), dev.resolve(request(headers = arrayOf(name to "203.0.113.9"))), name)
        }
        assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), dev.resolve(request(headers = arrayOf("Via" to "1.1 proxy (squid/6.10)"))))
    }

    @Test
    fun `a request whose address Tomcat took from forwarded headers is refused`() {
        val logs = mutableListOf<String>()
        val forwarded = request().apply { setAttribute("org.apache.tomcat.request.forwarded", true) }
        assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), DevAccountResolver(owner) { logs += it }.resolve(forwarded))
        assertTrue("the server took its address from forwarded headers" in logs.single(), logs.single())
    }

    @Test
    fun `the first refusal is logged once, with its kind, and sign-ins log nothing`() {
        val logs = mutableListOf<String>()
        val logged = DevAccountResolver(owner) { logs += it }
        logged.resolve(request())
        assertEquals(emptyList(), logs)
        logged.resolve(request(headers = arrayOf("X-Forwarded-For" to "192.0.2.50")))
        logged.resolve(request(peer = "192.0.2.50"))
        assertEquals(1, logs.size)
        assertTrue("refused a request because it carries a header a proxy or tunnel adds" in logs[0], logs[0])
    }

    @Test
    fun `a refusal's log line names its kind, never what the request sent`() {
        val marker = "devmark" + UUID.randomUUID().toString().take(8)
        val kinds = listOf(
            "it came from another machine" to listOf(request(peer = "192.0.2.50"), request(peer = ""), request(peer = "$marker.example")),
            "it carries a header a proxy or tunnel adds" to listOf(
                request(headers = arrayOf("X-Forwarded-$marker" to "1")),
                request(headers = arrayOf("X-Forwarded-For" to "192.0.2.50, $marker")),
                request(headers = arrayOf("Forwarded" to "for=$marker")),
                request(headers = arrayOf("Via" to "1.1 $marker")),
            ),
            "its Host isn't a loopback name" to listOf(
                request("$marker.example"),
                request("$marker.example:4301"),
                request("127.0.0.1.$marker.example"),
                request("$marker\u0007"),
                request("${"x".repeat(200)}$marker"),
                request(null),
                request().apply { addHeader("Host", "$marker.example") },
            ),
        )
        for ((kind, requests) in kinds) {
            for (refused in requests) {
                val lines = mutableListOf<String>()
                assertEquals(Resolution.Refused(Refusal.NOT_LOOPBACK), DevAccountResolver(owner) { lines += it }.resolve(refused))
                assertEquals(
                    listOf("Local sign-in refused a request because $kind. It admits only browsers on this machine. (Logged once.)"),
                    lines,
                )
                assertFalse(lines.any { marker in it || "192.0.2.50" in it }, lines.toString())
            }
        }
    }

    @Test
    fun `the picker passes its log on to local sign-in`() {
        val picked = pick(mapOf("ARCHIVE_DEV_ACCOUNT" to "owner@example.com:owner"), "127.0.0.1")
        picked.resolver.resolve(request(headers = arrayOf("Via" to "1.1 proxy")))
        assertTrue("because it carries a header a proxy or tunnel adds" in picked.logs.joinToString("\n"))
    }
}
