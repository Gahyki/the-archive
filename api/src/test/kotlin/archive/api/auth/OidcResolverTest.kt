package archive.api.auth

import archive.api.auth.FakeProvider.Companion.TOKEN
import archive.api.auth.FakeProvider.Companion.USERINFO
import archive.api.auth.FakeProvider.Companion.answer
import archive.api.auth.FakeProvider.Companion.form
import archive.api.auth.OidcFixtures.NOW
import archive.api.auth.OidcFixtures.SUB
import archive.api.contract.Account
import archive.api.contract.Role
import archive.grant.TestClock
import com.sun.net.httpserver.HttpExchange
import jakarta.servlet.http.Cookie
import org.springframework.mock.web.MockHttpServletRequest
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The OIDC session: taken from the cookie for 5 minutes, then read again at the provider (a fake one on loopback). */
class OidcResolverTest {
    private val clock = TestClock(NOW)
    private val logs = CopyOnWriteArrayList<String>()
    private val premium = Account(SUB, "premium@example.com", Role.PREMIUM)

    private class Setup(val provider: FakeProvider, val client: OidcClient, val resolver: OidcResolver)

    private fun <T> withResolver(budget: Duration = OidcResolver.BUDGET, callTimeout: Duration = OidcClient.CALL_TIMEOUT, issuer: String? = null, use: (Setup) -> T): T =
        FakeProvider().use { provider ->
            val settings = OidcFixtures.settings(issuer ?: provider.issuer)
            val client = OidcClient(settings, ProviderClient(settings, clock))
            use(Setup(provider, client, OidcResolver(client, clock, budget, callTimeout) { logs += it }))
        }

    private fun Setup.cookie(
        signedInAt: Instant = NOW,
        roleReadAt: Instant = signedInAt,
        role: Role = Role.PREMIUM,
        refreshToken: String = "fake-refresh-token-0",
        sub: String = SUB,
    ): String = client.session.seal(Session(sub, "premium@example.com", role, refreshToken, signedInAt.epochSecond, roleReadAt.epochSecond).toJson())

    private fun Setup.resolve(vararg values: String, path: String = "/api/me", name: String = client.session.name): Resolution =
        resolver.resolve(
            MockHttpServletRequest("GET", path).apply {
                servletPath = path
                if (values.isNotEmpty()) {
                    setCookies(*values.map { Cookie(name, it) }.toTypedArray())
                }
            },
        )

    private fun Setup.assertEnded(resolution: Resolution) =
        assertEquals(Resolution.Refused(Refusal.SESSION_ENDED, listOf("archive-session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax")), resolution)

    /** The session in a Set-Cookie the resolver gave. */
    private fun Setup.session(resolution: Resolution): Session {
        val header = resolution.cookies.single()
        assertTrue(header.startsWith("archive-session="), header)
        return assertNotNull(Session.from(client.session.open(header.substringAfter('=').substringBefore(';'))))
    }

    @Test
    fun `a role read less than 5 minutes ago is taken from the cookie, with no call to the provider`() {
        withResolver { setup ->
            val cookie = setup.cookie()
            clock.now = NOW.plus(Duration.ofMinutes(5)).minusSeconds(1)
            assertEquals(Resolution.SignedIn(premium), setup.resolve(cookie))
            assertEquals(emptyList(), setup.provider.seen.toList())
        }
    }

    @Test
    fun `once the role is 5 minutes old it is read again, refresh then userinfo, and a new cookie carries the new refresh token`() {
        withResolver { setup ->
            val cookie = setup.cookie()
            clock.now = NOW.plus(Duration.ofMinutes(5))
            val resolution = assertIs<Resolution.SignedIn>(setup.resolve(cookie))
            assertEquals(premium, resolution.account)
            val renewed = setup.session(resolution)
            assertEquals("fake-refresh-token-1", renewed.refreshToken)
            assertEquals(NOW.epochSecond, renewed.signedInAt)
            assertEquals(clock.now.epochSecond, renewed.roleReadAt)
            assertTrue(resolution.cookies.single().contains("; Max-Age=${24 * 3600 - 300};"), resolution.cookies.single())
            val refresh = form(setup.provider.last(TOKEN).body)
            assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "fake-refresh-token-0"), refresh)
            assertEquals("Bearer fake-access-token-1", setup.provider.last(USERINFO).headers.getFirst("Authorization"))
            val newCookie = resolution.cookies.single().substringAfter('=').substringBefore(';')
            assertEquals(Resolution.SignedIn(premium), setup.resolve(newCookie))
            assertEquals(1, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `a role changed at the provider shows at the next read`() {
        withResolver { setup ->
            setup.provider.userinfo += ("role" to "owner")
            clock.now = NOW.plus(Duration.ofMinutes(6))
            val resolution = assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie()))
            assertEquals(Role.OWNER, resolution.account.role)
            assertEquals(Role.OWNER, setup.session(resolution).role)
        }
    }

    @Test
    fun `a clear no ends the session at once, clears its cookie and logs nothing - invalid_grant, another sub, a member, claims that don't fit`() {
        val cases: List<Pair<String, (FakeProvider) -> Unit>> = listOf(
            "invalid_grant" to { p -> p.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant")) } },
            "another sub" to { p -> p.userinfo += ("sub" to "user_456") },
            "a member" to { p -> p.userinfo += ("role" to "member") },
            "an unknown role" to { p -> p.userinfo += ("role" to "admin") },
            "an email that isn't verified" to { p -> p.userinfo += ("email_verified" to false) },
            "no email" to { p -> p.userinfo -= "email" },
        )
        for ((what, change) in cases) {
            withResolver { setup ->
                change(setup.provider)
                clock.now = NOW.plus(Duration.ofMinutes(5))
                setup.assertEnded(setup.resolve(setup.cookie()))
                assertEquals(1, setup.provider.count(TOKEN), what)
                assertTrue(setup.provider.count(USERINFO) <= 1, what)
                assertEquals(emptyList(), logs.toList(), what)
            }
        }
    }

    @Test
    fun `a no that isn't about the session, but the setup's or the provider's, ends it at once too, and is logged`() {
        val cases: List<Triple<String, String, (FakeProvider) -> Unit>> = listOf(
            Triple("a client secret the provider refuses", " answered 401 (invalid_client) to the token request") { p ->
                p.on(TOKEN) { exchange, _ -> answer(exchange, 401, mapOf("error" to "invalid_client")) }
            },
            Triple("a request the provider refuses", " answered 400 (invalid_request) to the token request") { p ->
                p.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_request")) }
            },
            Triple("a token endpoint that isn't there", " answered 404 to the token request") { p ->
                p.on(TOKEN) { exchange, _ -> answer(exchange, 404, mapOf("error" to mapOf("code" to "not_found"))) }
            },
            Triple("userinfo refusing the access token the refresh just gave", " answered 401 (invalid_token) to the userinfo request") { p ->
                p.on(USERINFO) { exchange, _ -> answer(exchange, 401, mapOf("error" to "invalid_token")) }
            },
            Triple("userinfo forbidden", " answered 403 (insufficient_scope) to the userinfo request") { p ->
                p.on(USERINFO) { exchange, _ -> answer(exchange, 403, mapOf("error" to "insufficient_scope")) }
            },
            Triple("a userinfo answer that isn't JSON", "'s answer to the userinfo request was not understood") { p ->
                p.on(USERINFO) { exchange, _ -> answer(exchange, 200, "<html>", "text/html") }
            },
        )
        for ((what, answered, change) in cases) {
            logs.clear()
            withResolver { setup ->
                change(setup.provider)
                clock.now = NOW.plus(Duration.ofMinutes(5))
                setup.assertEnded(setup.resolve(setup.cookie()))
                assertEquals(1, setup.provider.count(TOKEN), what)
                assertEquals(listOf("A session ended because reading its role again failed: The provider$answered."), logs.toList(), what)
            }
        }
    }

    @Test
    fun `no answer, a timeout, a 5xx or a 429 gets one more try, then ends the session`() {
        for (status in listOf(500, 503, 429)) {
            withResolver { setup ->
                setup.provider.on(TOKEN) { exchange, _ -> answer(exchange, status, mapOf("error" to "temporarily_unavailable")) }
                clock.now = NOW.plus(Duration.ofMinutes(5))
                setup.assertEnded(setup.resolve(setup.cookie()))
                assertEquals(2, setup.provider.count(TOKEN), "$status")
            }
        }
        withResolver { setup ->
            setup.provider.on(USERINFO) { exchange, _ -> answer(exchange, 502, null) }
            clock.now = NOW.plus(Duration.ofMinutes(5))
            setup.assertEnded(setup.resolve(setup.cookie()))
            assertEquals(listOf(1, 2), listOf(setup.provider.count(TOKEN), setup.provider.count(USERINFO)))
        }
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        withResolver(issuer = "http://127.0.0.1:$closedPort/api/oauth2") { setup ->
            clock.now = NOW.plus(Duration.ofMinutes(5))
            setup.assertEnded(setup.resolve(setup.cookie()))
        }
        assertTrue(logs.isNotEmpty() && logs.all { it.startsWith("A session ended because reading its role again failed: The provider ") }, logs.toString())
    }

    @Test
    fun `one failed try and a good second one keep the session`() {
        withResolver { setup ->
            val tries = AtomicInteger()
            setup.provider.on(TOKEN) { exchange, _ ->
                if (tries.incrementAndGet() == 1) {
                    answer(exchange, 503, null)
                } else {
                    answer(exchange, 200, mapOf("access_token" to "fake-access-token-9", "token_type" to "Bearer", "refresh_token" to "fake-refresh-token-9"))
                }
            }
            clock.now = NOW.plus(Duration.ofMinutes(5))
            val resolution = assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie()))
            assertEquals("fake-refresh-token-9", setup.session(resolution).refreshToken)
            assertEquals(2, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `the one more try is the whole read's - a refresh that needed it leaves none for userinfo`() {
        withResolver { setup ->
            val tries = AtomicInteger()
            setup.provider.on(TOKEN) { exchange, _ ->
                if (tries.incrementAndGet() == 1) {
                    answer(exchange, 503, null)
                } else {
                    answer(exchange, 200, mapOf("access_token" to "fake-access-token-9", "token_type" to "Bearer", "refresh_token" to "fake-refresh-token-9"))
                }
            }
            setup.provider.on(USERINFO) { exchange, _ -> answer(exchange, 503, null) }
            clock.now = NOW.plus(Duration.ofMinutes(5))
            setup.assertEnded(setup.resolve(setup.cookie()))
            assertEquals(listOf(2, 1), listOf(setup.provider.count(TOKEN), setup.provider.count(USERINFO)))
        }
    }

    @Test
    fun `the read and its retry fit in the budget`() {
        withResolver(budget = Duration.ofMillis(1_200), callTimeout = Duration.ofMillis(500)) { setup ->
            setup.client.provider.endpoints(Duration.ofSeconds(5))
            setup.provider.on(TOKEN) { exchange, _ ->
                Thread.sleep(3_000)
                answer(exchange, 200, null)
            }
            clock.now = NOW.plus(Duration.ofMinutes(5))
            val started = System.nanoTime()
            setup.assertEnded(setup.resolve(setup.cookie()))
            val took = (System.nanoTime() - started) / 1_000_000
            assertTrue(took < 2_500, "the read took $took ms")
            assertEquals(2, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `a session ends 24 hours after sign-in, fresh role or not`() {
        withResolver { setup ->
            val signedIn = NOW.minus(Duration.ofHours(24))
            clock.now = NOW.minusSeconds(1)
            assertEquals(Resolution.SignedIn(premium), setup.resolve(setup.cookie(signedIn, roleReadAt = NOW.minusSeconds(60))))
            clock.now = NOW
            setup.assertEnded(setup.resolve(setup.cookie(signedIn, roleReadAt = NOW.minusSeconds(60))))
            setup.assertEnded(setup.resolve(setup.cookie(signedIn.minusSeconds(3_600), roleReadAt = NOW.minusSeconds(600))))
            assertEquals(emptyList(), setup.provider.seen.toList())
        }
    }

    @Test
    fun `a role read ahead of the clock is read again`() {
        withResolver { setup ->
            assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie(roleReadAt = NOW.plusSeconds(120))))
            assertEquals(1, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `no cookie is no credentials, and a bad one, two, or one sealed for the state cookie end the session`() {
        withResolver { setup ->
            assertEquals(Resolution.Refused(Refusal.NO_CREDENTIALS), setup.resolve())
            val good = setup.cookie()
            val stateValue = setup.client.state.seal(setup.cookie().let { setup.client.session.open(it)!! })
            val sealedRole = setup.client.session.seal(setup.client.session.open(good)!!.put("role", "admin"))
            val noToken = setup.client.session.seal(setup.client.session.open(good)!!.put("rt", "has spaces"))
            for (bad in listOf("", "x", good.dropLast(1), good.dropLast(2) + "AA", stateValue, sealedRole, noToken)) {
                setup.assertEnded(setup.resolve(bad))
            }
            setup.assertEnded(setup.resolve(good, good))
            assertEquals(Resolution.Refused(Refusal.NO_CREDENTIALS), setup.resolve(good, name = "__Host-archive-session"))
            assertEquals(emptyList(), setup.provider.seen.toList())
        }
    }

    @Test
    fun `the sign-in routes never read the role again`() {
        withResolver { setup ->
            clock.now = NOW.plus(Duration.ofHours(1))
            val stale = setup.cookie()
            for (path in SignInRoutes.PUBLIC_PATHS) {
                assertEquals(Resolution.Refused(Refusal.NO_CREDENTIALS), setup.resolve(stale, path = path))
            }
            val encoded = MockHttpServletRequest("POST", "/api/auth/sign%2Dout").apply {
                servletPath = SignInRoutes.SIGN_OUT
                setCookies(Cookie(setup.client.session.name, stale))
            }
            assertEquals(Resolution.Refused(Refusal.NO_CREDENTIALS), setup.resolver.resolve(encoded))
            assertEquals(emptyList(), setup.provider.seen.toList())
        }
    }

    @Test
    fun `parallel requests with the same stale cookie share one read, and so do ones that come soon after`() {
        withResolver { setup ->
            val arrived = CountDownLatch(1)
            val release = CountDownLatch(1)
            val tokens = AtomicInteger()
            setup.provider.on(TOKEN) { exchange, _ ->
                val n = tokens.incrementAndGet()
                arrived.countDown()
                release.await(10, TimeUnit.SECONDS)
                answer(exchange, 200, mapOf("access_token" to "fake-access-token-$n", "token_type" to "Bearer", "refresh_token" to "fake-refresh-token-$n"))
            }
            clock.now = NOW.plus(Duration.ofMinutes(10))
            val stale = setup.cookie()
            val callers = Executors.newVirtualThreadPerTaskExecutor()
            val answers = (1..8).map { callers.submit<Resolution> { setup.resolve(stale) } }
            assertTrue(arrived.await(10, TimeUnit.SECONDS))
            Thread.sleep(300)
            release.countDown()
            val cookies = answers.map { assertIs<Resolution.SignedIn>(it.get(10, TimeUnit.SECONDS)).cookies.single() }
            callers.shutdown()
            assertEquals(1, cookies.toSet().size)
            assertEquals(listOf(1, 1), listOf(setup.provider.count(TOKEN), setup.provider.count(USERINFO)))
            clock.now = clock.now.plus(OidcResolver.SHARED_FOR).minusSeconds(1)
            assertEquals(cookies.first().substringBefore("; Max-Age"), setup.resolve(stale).cookies.single().substringBefore("; Max-Age"))
            assertEquals(1, setup.provider.count(TOKEN))
            clock.now = clock.now.plusSeconds(1)
            assertIs<Resolution.SignedIn>(setup.resolve(stale))
            assertEquals(2, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `parallel requests share an ended read too - one refresh for all, each told to clear the cookie`() {
        val cases: List<Triple<Int, Int, (HttpExchange) -> Unit>> = listOf(
            Triple(400, 1) { exchange -> answer(exchange, 400, mapOf("error" to "invalid_grant")) },
            Triple(503, 2) { exchange -> answer(exchange, 503, null) },
        )
        for ((status, tries, refuse) in cases) {
            withResolver { setup ->
                val arrived = CountDownLatch(1)
                val release = CountDownLatch(1)
                setup.provider.on(TOKEN) { exchange, _ ->
                    arrived.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    refuse(exchange)
                }
                clock.now = NOW.plus(Duration.ofMinutes(10))
                val stale = setup.cookie()
                val callers = Executors.newVirtualThreadPerTaskExecutor()
                val answers = (1..8).map { callers.submit<Resolution> { setup.resolve(stale) } }
                assertTrue(arrived.await(10, TimeUnit.SECONDS))
                Thread.sleep(300)
                release.countDown()
                for (answer in answers) {
                    setup.assertEnded(answer.get(10, TimeUnit.SECONDS))
                }
                callers.shutdown()
                assertEquals(tries, setup.provider.count(TOKEN), "$status")
                assertEquals(0, setup.provider.count(USERINFO), "$status")
            }
        }
    }

    @Test
    fun `a read's outcome is let go once its 30 s are up, and at once when the clock moves back`() {
        withResolver { setup ->
            clock.now = NOW.plus(Duration.ofMinutes(10))
            for (n in 1..5) {
                assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie(refreshToken = "fake-refresh-token-old-$n")))
            }
            assertEquals(5, setup.resolver.readsKept())
            clock.now = clock.now.plus(OidcResolver.SHARED_FOR)
            assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie(refreshToken = "fake-refresh-token-old-6")))
            assertEquals(1, setup.resolver.readsKept())
            val tokens = setup.provider.count(TOKEN)
            clock.now = clock.now.minusSeconds(1)
            assertIs<Resolution.SignedIn>(setup.resolve(setup.cookie(refreshToken = "fake-refresh-token-old-6")))
            assertEquals(tokens + 1, setup.provider.count(TOKEN))
        }
    }

    @Test
    fun `nothing a session holds reaches the log`() {
        withResolver { setup ->
            setup.provider.on(TOKEN) { exchange, _ -> answer(exchange, 503, mapOf("error" to "temporarily_unavailable", "error_description" to "fake-refresh-token-0 fake-access-token")) }
            clock.now = NOW.plus(Duration.ofMinutes(5))
            val cookie = setup.cookie()
            setup.assertEnded(setup.resolve(cookie))
            assertTrue(logs.isNotEmpty())
            for (secret in listOf(cookie, "fake-refresh-token", "fake-access-token", SUB, "premium@example.com", OidcFixtures.CLIENT_SECRET)) {
                assertTrue(logs.none { it.contains(secret) }, logs.toString())
            }
        }
    }
}
