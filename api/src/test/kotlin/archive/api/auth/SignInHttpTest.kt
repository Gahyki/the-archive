package archive.api.auth

import archive.api.auth.FakeProvider.Companion.KEYS
import archive.api.auth.FakeProvider.Companion.REVOKE
import archive.api.auth.FakeProvider.Companion.TOKEN
import archive.api.auth.FakeProvider.Companion.USERINFO
import archive.api.auth.FakeProvider.Companion.answer
import archive.api.auth.FakeProvider.Companion.form
import archive.api.testing.ApiHttpTest
import archive.openapi.OddRequests
import archive.openapi.OddRequests.Route
import archive.openapi.OpenApiSpec
import archive.openapi.RequestCheck
import archive.openapi.SpecResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sign-in end to end through the api's own routes, with the provider faked: start, callback, sessions read again, sign-out. */
@ExtendWith(OutputCaptureExtension::class)
class SignInHttpTest : OidcHttpTest() {
    companion object {
        private val provider = FakeProvider()

        @JvmStatic
        @DynamicPropertySource
        fun oidc(registry: DynamicPropertyRegistry) = register(registry, provider)

        @JvmStatic
        @AfterAll
        fun stopProvider() = provider.close()
    }

    @BeforeEach
    fun fresh() {
        provider.reset()
        clock.now = OidcFixtures.NOW
    }

    /** TheWeb's ID token for a sign-in started now. */
    private fun idToken(nonce: String?, overrides: Map<String, Any?> = emptyMap()): Map<String, Any?> =
        OidcFixtures.claims(provider.issuer, mapOf("nonce" to nonce, "iat" to clock.now.epochSecond, "exp" to clock.now.epochSecond + 300) + overrides)

    /** A whole sign-in: start, the provider's answer with this ID token's claims, and the session cookie. */
    private fun signIn(claims: Map<String, Any?> = emptyMap()): String {
        val started = start()
        provider.idTokenClaims = idToken(started.nonce, claims)
        val answer = callback(answered(started, issuer = provider.issuer), started.cookie)
        assertEquals("/", answer.header("Location"), answer.toString())
        return assertNotNull(value(answer, SESSION_COOKIE)).also { assertTrue(it.isNotEmpty()) }
    }

    private fun assertFailed(answer: SpecResponse) {
        assertEquals(303, answer.status)
        assertEquals(SignInController.FAILED, answer.header("Location"))
        assertEquals(listOf("$STATE_COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"), answer.headerValues("Set-Cookie"))
    }

    @Test
    fun `start sends the browser to the provider's authorize endpoint with S256 and a sealed state cookie`() {
        val answer = http.get(SignInRoutes.START)
        assertEquals(302, answer.status)
        assertEquals(ApiHttpTest.EVERY_ANSWER, answer.headers.mapKeys { it.key.lowercase() }.filterKeys { it in ApiHttpTest.EVERY_ANSWER }.mapValues { it.value.single() })
        val location = URI(answer.header("Location")!!)
        assertEquals("${provider.issuer}/authorize", "${location.scheme}://${location.rawAuthority}${location.rawPath}")
        val started = start()
        assertEquals(
            listOf("response_type", "client_id", "redirect_uri", "scope", "state", "nonce", "code_challenge", "code_challenge_method"),
            started.query.keys.toList(),
        )
        assertEquals(listOf("code", "archive", OidcFixtures.REDIRECT_URL, "openid email", "S256"), listOf("response_type", "client_id", "redirect_uri", "scope", "code_challenge_method").map(started.query::getValue))
        assertTrue("scope=openid%20email" in answer.header("Location")!!)
        for (name in listOf("state", "nonce", "code_challenge")) {
            assertTrue(Regex("^[A-Za-z0-9_-]{43}$").matches(started.query.getValue(name)), name)
        }
        assertTrue(answer.headerValues("Set-Cookie").single().matches(Regex("^$STATE_COOKIE=[A-Za-z0-9_-]+; Max-Age=600; Path=/; HttpOnly; SameSite=Lax$")))
        provider.idTokenClaims = idToken(started.nonce)
        callback(answered(started, issuer = provider.issuer), started.cookie)
        val verifier = form(provider.last(TOKEN).body).getValue("code_verifier")
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        assertEquals(started.query.getValue("code_challenge"), challenge)
        assertEquals(43, verifier.length)
    }

    @Test
    fun `a good callback signs in a premium account, and api me answers it`() {
        val started = start()
        provider.idTokenClaims = idToken(started.nonce)
        val answer = callback(answered(started, issuer = provider.issuer), started.cookie)
        assertEquals(303, answer.status)
        assertEquals("/", answer.header("Location"))
        val cookies = answer.headerValues("Set-Cookie")
        assertEquals("$STATE_COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", cookies[0])
        assertTrue(cookies[1].matches(Regex("^$SESSION_COOKIE=[A-Za-z0-9_-]+; Max-Age=86400; Path=/; HttpOnly; SameSite=Lax$")), cookies[1])
        val token = form(provider.last(TOKEN).body)
        assertEquals(listOf("authorization_code", "fake-code-1", OidcFixtures.REDIRECT_URL), listOf("grant_type", "code", "redirect_uri").map(token::getValue))
        val me = http.get("/api/me", session(value(answer, SESSION_COOKIE)!!))
        assertEquals(200, me.status)
        assertEquals("""{"account":{"sub":"user_123","email":"premium@example.com","role":"premium"}}""", me.text)
        assertEquals(emptyList(), me.headerValues("Set-Cookie"))
    }

    @Test
    fun `a member gets a session, then 403 on account routes`() {
        val cookie = signIn(mapOf("role" to "member"))
        val me = http.get("/api/me", session(cookie))
        assertEquals(403, me.status)
        assertEquals("forbidden", me.errorCode())
        assertEquals(401, http.get("/api/me").status)
    }

    @Test
    fun `a callback that doesn't check out fails, with no session and the state cookie cleared`() {
        val cases: List<Pair<String, (Started) -> SpecResponse>> = listOf(
            "no state cookie" to { s -> callback(answered(s, issuer = provider.issuer)) },
            "another state" to { s -> callback(answered(start(), issuer = provider.issuer), s.cookie) },
            "another iss" to { s -> callback(answered(s, issuer = "${provider.issuer}/"), s.cookie) },
            "no iss" to { s -> callback("code=fake-code-1&state=${encode(s.state)}", s.cookie) },
            "no code" to { s -> callback("state=${encode(s.state)}&iss=${encode(provider.issuer)}", s.cookie) },
            "a code that isn't a token" to { s -> callback(answered(s, code = encode("fake code!"), issuer = provider.issuer), s.cookie) },
            "an error from the provider" to { s -> callback("error=access_denied&state=${encode(s.state)}&iss=${encode(provider.issuer)}", s.cookie) },
            "a state cookie past its 10 minutes" to { s ->
                clock.now = clock.now.plus(Duration.ofMinutes(10))
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "a state cookie that was changed" to { s -> callback(answered(s, issuer = provider.issuer), s.cookie.dropLast(2) + "AA") },
            "a code the provider refuses" to { s ->
                provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant")) }
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "an ID token for another sign-in (nonce)" to { s ->
                provider.idTokenClaims = idToken(OidcFixtures.NONCE)
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "an ID token for another client" to { s ->
                provider.idTokenClaims = idToken(s.nonce, mapOf("aud" to "other"))
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "an ID token signed with another key" to { s ->
                val forged = OidcFixtures.signed(idToken(s.nonce), key = OidcFixtures.otherKey.private)
                provider.on(TOKEN) { exchange, _ ->
                    answer(exchange, 200, mapOf("access_token" to "fake-access-token-0", "token_type" to "Bearer", "refresh_token" to "fake-refresh-token-0", "id_token" to forged))
                }
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "an email that isn't verified" to { s ->
                provider.idTokenClaims = idToken(s.nonce, mapOf("email_verified" to false))
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "an unknown role" to { s ->
                provider.idTokenClaims = idToken(s.nonce, mapOf("role" to "admin"))
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
            "a provider that doesn't answer" to { s ->
                provider.on(TOKEN) { exchange, _ -> answer(exchange, 503, null) }
                callback(answered(s, issuer = provider.issuer), s.cookie)
            },
        )
        for ((what, call) in cases) {
            provider.reset()
            clock.now = OidcFixtures.NOW
            val started = start()
            val tokensBefore = provider.count(TOKEN)
            val answer = call(started)
            assertFailed(answer)
            assertNull(value(answer, SESSION_COOKIE), what)
            if (what in setOf("no state cookie", "another state", "another iss", "no iss", "no code", "a code that isn't a token", "an error from the provider", "a state cookie past its 10 minutes")) {
                assertEquals(tokensBefore, provider.count(TOKEN), "$what: the code was swapped")
            }
        }
        assertEquals(400, callback("state=a&state=b", start().cookie, RequestCheck.INVALID).status)
    }

    @Test
    fun `a refused code is the caller's and stays out of the log, a refused client is the setup's and is logged`(output: CapturedOutput) {
        val start = output.all.length
        provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant")) }
        val used = start()
        assertFailed(callback(answered(used, issuer = provider.issuer), used.cookie))
        assertEquals(emptyList(), OddRequests.warnings(output.all.substring(start)))
        provider.on(TOKEN) { exchange, _ -> answer(exchange, 401, mapOf("error" to "invalid_client")) }
        val refused = start()
        assertFailed(callback(answered(refused, issuer = provider.issuer), refused.cookie))
        val warnings = OddRequests.warnings(output.all.substring(start))
        assertEquals(1, warnings.size, warnings.toString())
        assertTrue("Sign-in failed: The provider answered 401 (invalid_client) to the token request." in warnings.single(), warnings.toString())
    }

    @Test
    fun `an error the provider sends back is logged once the state checks out, but for access_denied and codes that aren't standard`(output: CapturedOutput) {
        val start = output.all.length
        fun sentBack(error: String, started: Started = start(), state: String = started.state) =
            assertFailed(callback("error=$error&code=fake-code-1&state=${encode(state)}&iss=${encode(provider.issuer)}", started.cookie))
        val standard = listOf(
            "invalid_request", "unauthorized_client", "unsupported_response_type", "invalid_scope", "server_error", "temporarily_unavailable",
            "interaction_required", "login_required", "account_selection_required", "consent_required", "invalid_request_uri",
            "invalid_request_object", "request_not_supported", "request_uri_not_supported", "registration_not_supported",
        )
        standard.forEach { sentBack(it) }
        sentBack("server_error", state = start().state)
        sentBack("access_denied")
        sentBack("fake-error")
        val warnings = OddRequests.warnings(output.all.substring(start))
        assertEquals(standard.size, warnings.size, warnings.toString())
        standard.zip(warnings).forEach { (error, line) -> assertTrue(line.endsWith("Sign-in failed: the provider sent back $error."), line) }
        assertEquals(0, provider.count(TOKEN))
    }

    @Test
    fun `a session is read again once its role is 5 minutes old, and the new cookie survives an error answer`() {
        val first = signIn()
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        val me = http.get("/api/me", session(first))
        assertEquals(200, me.status)
        val second = assertNotNull(value(me, SESSION_COOKIE))
        assertEquals(1, provider.count(USERINFO))
        assertEquals(200, http.get("/api/me", session(second)).status)
        assertEquals(1, provider.count(USERINFO))
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        val missing = http.get("/api/assets/${UUID.randomUUID()}", session(second))
        assertEquals(404, missing.status)
        val third = assertNotNull(value(missing, SESSION_COOKIE))
        assertTrue(third.isNotEmpty() && third != second)
        provider.userinfo += ("role" to "member")
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        val ended = http.get("/api/me", session(third))
        assertEquals(401, ended.status)
        assertEquals("unauthenticated", ended.errorCode())
        assertEquals(listOf("$SESSION_COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"), ended.headerValues("Set-Cookie"))
    }

    @Test
    fun `a session that ends, a bad cookie, or one past its 24 hours is 401 with the cookie cleared`() {
        val cookie = signIn()
        val other = signIn()
        provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant")) }
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        for (sent in listOf(cookie, "not-a-sealed-value", cookie.dropLast(3))) {
            val answer = http.get("/api/status", session(sent))
            assertEquals(401, answer.status)
            assertEquals("", value(answer, SESSION_COOKIE))
        }
        val tokens = provider.count(TOKEN)
        clock.now = OidcFixtures.NOW.plus(Duration.ofHours(24))
        val capped = http.get("/api/me", session(other))
        assertEquals(401, capped.status)
        assertEquals("", value(capped, SESSION_COOKIE))
        assertEquals(tokens, provider.count(TOKEN))
    }

    @Test
    fun `sign-out needs the app's Origin, revokes at the provider and clears both cookies whatever it answers`() {
        val cookie = signIn()
        val refreshToken = assertNotNull(opened(cookie)).refreshToken
        val refused = http.post(SignInRoutes.SIGN_OUT, headers = session(cookie))
        assertEquals(403, refused.status)
        assertEquals("origin_refused", refused.errorCode())
        assertEquals(0, provider.count(REVOKE))
        clock.now = clock.now.plus(Duration.ofHours(1))
        val tokens = provider.count(TOKEN)
        val answer = http.post(SignInRoutes.SIGN_OUT, headers = session(cookie) + ("Origin" to WEB_ORIGIN))
        assertEquals(204, answer.status)
        assertEquals(
            listOf("$STATE_COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", "$SESSION_COOKIE=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"),
            answer.headerValues("Set-Cookie"),
        )
        assertEquals(tokens, provider.count(TOKEN), "sign-out read the session again")
        val revoke = form(provider.last(REVOKE).body)
        assertEquals(refreshToken, revoke.getValue("token"))
        assertTrue(provider.last(REVOKE).headers.getFirst("Authorization").startsWith("Basic "))
        provider.on(REVOKE) { exchange, _ -> answer(exchange, 503, null) }
        val down = http.post(SignInRoutes.SIGN_OUT, headers = session(signIn()) + ("Origin" to WEB_ORIGIN))
        assertEquals(204, down.status)
        assertEquals(listOf("", ""), listOf(value(down, STATE_COOKIE), value(down, SESSION_COOKIE)))
        assertEquals(204, http.post(SignInRoutes.SIGN_OUT, headers = mapOf("Origin" to WEB_ORIGIN)).status)
    }

    @Test
    fun `nothing sign-in sends or gets reaches the log`(output: CapturedOutput) {
        val start = output.all.length
        val started = start()
        provider.idTokenClaims = idToken(started.nonce)
        val callback = callback(answered(started, code = "fake-code-77", issuer = provider.issuer), started.cookie)
        val first = assertNotNull(value(callback, SESSION_COOKIE))
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        val second = assertNotNull(value(http.get("/api/me", session(first)), SESSION_COOKIE))
        provider.on(USERINFO) { exchange, _ -> answer(exchange, 503, null) }
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        assertEquals(401, http.get("/api/me", session(second)).status)
        val again = start()
        provider.idTokenClaims = idToken("fake-other-nonce")
        assertFailed(callback(answered(again, code = "fake-code-78", issuer = provider.issuer), again.cookie))
        provider.on(REVOKE) { exchange, _ -> answer(exchange, 500, mapOf("error" to "server_error", "error_description" to "fake-refresh-token")) }
        http.post(SignInRoutes.SIGN_OUT, headers = session(second) + ("Origin" to WEB_ORIGIN))
        val log = output.all.substring(start)
        val secrets = listOf(
            OidcFixtures.CLIENT_SECRET, SESSION_SECRET, "fake-code-7", "fake-refresh-token", "fake-access-token", "fake-other-nonce",
            started.state, started.nonce, started.cookie, again.state, again.cookie, first, second, OidcFixtures.SUB, "premium@example.com",
        )
        assertEquals(emptyList(), OddRequests.leaks(log, secrets))
        assertTrue("Sign-in refused the provider's ID token: nonce is not the one sent." in log, log)
        assertTrue(OddRequests.warnings(log).size == 3, OddRequests.warnings(log).joinToString("\n"))
    }

    @Test
    fun `the odd-request corpus on the sign-in routes with OIDC on`(output: CapturedOutput) = corpus(output)

    @Test
    fun `the same with org apache and org springframework at DEBUG`(output: CapturedOutput) =
        ApiHttpTest.atDebug("org.apache", "org.springframework") { corpus(output) }

    private fun corpus(output: CapturedOutput) {
        val start = output.all.length
        val marker = "oddmark" + HexFormat.of().formatHex(ByteArray(6).also(SecureRandom()::nextBytes))
        val odd = OddRequests(marker)
        val pathRefusals = mapOf("path" to setOf(401), "body" to setOf(413))
        val routes = listOf(
            Route("GET", SignInRoutes.START, ok = setOf(302), refusals = pathRefusals),
            Route("GET", "${SignInRoutes.CALLBACK}?code=fake-code&state=fake-state&iss=x", ok = setOf(303), refusals = pathRefusals, served = setOf("GET", "HEAD")),
            Route(
                "POST", SignInRoutes.SIGN_OUT, listOf(OddRequests.HOST, "Origin" to WEB_ORIGIN, "Cookie" to "$SESSION_COOKIE=$marker"), "",
                ok = setOf(204), refusals = pathRefusals + ("Origin" to setOf(403)),
            ),
            Route("GET", "/api/me", listOf(OddRequests.HOST, "Cookie" to "$SESSION_COOKIE=$marker"), ok = setOf(401), refusals = pathRefusals, served = setOf("GET", "HEAD")),
        )
        val cases = routes.flatMap { route -> odd.forRoute(route).map { it.copy(name = "${route.name}: ${it.name}") } }
        val problems = odd.undocumented(OpenApiSpec.api, routes, setOf(OddRequests.TOO_LONG, 413)) + odd.check(port, cases, ApiHttpTest.EVERY_ANSWER)
        val leaked = OddRequests.leaks(output.all.substring(start), listOf(marker))
        val warnings = OddRequests.warnings(output.all.substring(start))
        assertTrue(
            problems.isEmpty() && leaked.isEmpty() && warnings.isEmpty(),
            "${problems.size} of ${cases.size} answers are wrong:\n" + problems.take(60).joinToString("\n") +
                "\nthe log holds what the caller sent:\n" + leaked.joinToString("\n") + "\nwarnings:\n" + warnings.joinToString("\n"),
        )
        assertEquals(0, provider.count(TOKEN) + provider.count(USERINFO) + provider.count(REVOKE) + provider.count(KEYS))
    }
}
