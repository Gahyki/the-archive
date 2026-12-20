package archive.api.auth

import archive.api.auth.FakeProvider.Companion.DISCOVERY
import archive.api.auth.FakeProvider.Companion.KEYS
import archive.api.auth.FakeProvider.Companion.REVOKE
import archive.api.auth.FakeProvider.Companion.TOKEN
import archive.api.auth.FakeProvider.Companion.USERINFO
import archive.api.auth.FakeProvider.Companion.answer
import archive.api.auth.FakeProvider.Companion.form
import archive.api.auth.OidcFixtures.CLIENT_ID
import archive.api.auth.OidcFixtures.CLIENT_SECRET
import archive.api.auth.OidcFixtures.KID
import archive.grant.TestClock
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How the api calls the OpenID Connect provider and reads its answers, against a fake provider on loopback. */
class ProviderClientTest {
    private val timeout: Duration = Duration.ofSeconds(10)
    private val clock = TestClock(OidcFixtures.NOW)

    private fun <T> withProvider(use: (FakeProvider, ProviderClient) -> T): T =
        FakeProvider().use { provider -> use(provider, ProviderClient(OidcFixtures.settings(provider.issuer), clock)) }

    private fun refused(transient: Boolean, call: () -> Unit): ProviderException {
        val error = assertFailsWith<ProviderException> { call() }
        assertEquals(transient, error.transient, error.message)
        for (secret in listOf(CLIENT_SECRET, "fake-code", "fake-refresh-token", "fake-access-token", "fake-verifier")) {
            assertFalse(secret in error.message.orEmpty(), error.message)
        }
        return error
    }

    @Test
    fun `discovery is read once and kept, with every endpoint on the issuer's origin`() {
        withProvider { provider, client ->
            val endpoints = client.endpoints(timeout)
            assertEquals(URI("${provider.issuer}/authorize"), endpoints.authorization)
            assertEquals(URI("${provider.issuer}/token"), endpoints.token)
            assertEquals(URI("${provider.issuer}/userinfo"), endpoints.userinfo)
            assertEquals(URI("${provider.issuer}/jwks"), endpoints.jwks)
            assertEquals(URI("${provider.issuer}/revoke"), endpoints.revocation)
            client.endpoints(timeout)
            client.refresh("fake-refresh-token-0", timeout)
            assertEquals(1, provider.count(DISCOVERY))
        }
    }

    @Test
    fun `a discovery document for another issuer, or with an endpoint anywhere else, is refused and not kept`() {
        withProvider { provider, client ->
            val good = provider.discovery
            val port = URI(provider.origin).port
            val otherPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
            val bad = listOf(
                mapOf("issuer" to "${provider.issuer}/"),
                mapOf("issuer" to "https://app.gahyki.com/api/oauth2"),
                mapOf("issuer" to null),
                mapOf("token_endpoint" to "http://127.0.0.1:$otherPort/api/oauth2/token"),
                mapOf("token_endpoint" to "http://localhost:$port/api/oauth2/token"),
                mapOf("token_endpoint" to "https://127.0.0.1:$port/api/oauth2/token"),
                mapOf("token_endpoint" to "http://someone@127.0.0.1:$port/api/oauth2/token"),
                mapOf("token_endpoint" to "${provider.issuer}/token?x=1"),
                mapOf("token_endpoint" to "${provider.issuer}/token#x"),
                mapOf("token_endpoint" to "/api/oauth2/token"),
                mapOf("token_endpoint" to null),
                mapOf("jwks_uri" to "https://evil.example/jwks"),
                mapOf("userinfo_endpoint" to 1),
                mapOf("revocation_endpoint" to null),
                mapOf("authorization_endpoint" to "http://127.0.0.1.evil.example:$port/authorize"),
            )
            for (overrides in bad) {
                provider.discovery = (good + overrides).filterValues { it != null }
                refused(transient = false) { client.endpoints(timeout) }
            }
            provider.discovery = good
            client.endpoints(timeout)
            assertEquals(bad.size + 1, provider.count(DISCOVERY))
            assertEquals(0, provider.count(TOKEN))
        }
    }

    @Test
    fun `calls go over HTTP 1-1 without an Upgrade, and a redirect is not followed`() {
        withProvider { provider, client ->
            val tokens = client.exchangeCode("fake-code", "fake-verifier-0123456789abcdefghijklmnopqrstuvwxyz", timeout)
            assertNotNull(tokens.idToken)
            assertTrue(provider.seen.isNotEmpty())
            for (request in provider.seen) {
                assertEquals("HTTP/1.1", request.protocol, request.path)
                assertFalse(request.headers.containsKey("Upgrade") || request.headers.containsKey("HTTP2-Settings"), request.path)
            }
            provider.on(USERINFO) { exchange, _ ->
                exchange.responseHeaders.add("Location", "${provider.issuer}/elsewhere")
                answer(exchange, 302, null)
            }
            assertEquals("The provider answered 302 to the userinfo request.", refused(transient = false) { client.userinfo("fake-access-token-1", timeout) }.message)
            assertEquals(0, provider.count("/api/oauth2/elsewhere"))
        }
    }

    @Test
    fun `no answer, a timeout, a 5xx or a 429 may work on another try, and the timeout covers the whole call`() {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val nobody = ProviderClient(OidcFixtures.settings("http://127.0.0.1:$closedPort/api/oauth2"), clock)
        assertEquals("The provider did not answer the discovery request.", refused(transient = true) { nobody.endpoints(timeout) }.message)
        withProvider { provider, client ->
            for (status in listOf(500, 502, 503, 504, 429)) {
                provider.on(TOKEN) { exchange, _ -> answer(exchange, status, mapOf("error" to "temporarily_unavailable")) }
                assertEquals(
                    "The provider answered $status (temporarily_unavailable) to the token request.",
                    refused(transient = true) { client.refresh("fake-refresh-token-0", timeout) }.message,
                )
            }
            provider.on(TOKEN) { exchange, _ ->
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, 100)
                try {
                    repeat(100) {
                        exchange.responseBody.write(' '.code)
                        exchange.responseBody.flush()
                        Thread.sleep(100)
                    }
                } catch (_: IOException) {
                }
            }
            val started = System.nanoTime()
            refused(transient = true) { client.refresh("fake-refresh-token-0", Duration.ofMillis(500)) }
            val took = (System.nanoTime() - started) / 1_000_000
            assertTrue(took < 3_000, "the call took $took ms")
        }
        withProvider { provider, client ->
            provider.on(DISCOVERY) { exchange, _ ->
                Thread.sleep(300)
                answer(exchange, 200, provider.discovery)
            }
            provider.on(TOKEN) { exchange, _ ->
                Thread.sleep(300)
                answer(exchange, 200, mapOf("error" to "late"))
            }
            refused(transient = true) { client.refresh("fake-refresh-token-0", Duration.ofMillis(450)) }
            assertEquals(1, provider.count(TOKEN))
        }
    }

    @Test
    fun `a refusal is a clear no, with the standard OAuth error code when there is one, and only invalid_grant from the token endpoint is the session's`() {
        withProvider { provider, client ->
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant", "error_description" to "fake-refresh-token used")) }
            val grant = refused(transient = false) { client.refresh("fake-refresh-token-0", timeout) }
            assertEquals("The provider answered 400 (invalid_grant) to the token request.", grant.message)
            assertTrue(grant.tokenRefused)
            assertTrue(refused(transient = false) { client.exchangeCode("fake-code-1", "fake-verifier", timeout) }.tokenRefused)
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 401, mapOf("error" to "invalid_client")) }
            val client401 = refused(transient = false) { client.refresh("fake-refresh-token-0", timeout) }
            assertEquals("The provider answered 401 (invalid_client) to the token request.", client401.message)
            assertFalse(client401.tokenRefused)
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, mapOf("error" to "made_up_by_someone")) }
            val madeUp = refused(transient = false) { client.refresh("fake-refresh-token-0", timeout) }
            assertEquals(listOf("The provider answered 400 to the token request.", false), listOf(madeUp.message, madeUp.tokenRefused))
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 400, """{"error":"invalid_grant"}""", "text/plain") }
            val plain = refused(transient = false) { client.refresh("fake-refresh-token-0", timeout) }
            assertEquals(listOf("The provider answered 400 to the token request.", false), listOf(plain.message, plain.tokenRefused))
            provider.on(USERINFO) { exchange, _ ->
                exchange.responseHeaders.add("WWW-Authenticate", "Bearer error=\"invalid_token\"")
                answer(exchange, 401, null)
            }
            val userinfo = refused(transient = false) { client.userinfo("fake-access-token-1", timeout) }
            assertEquals(listOf("The provider answered 401 to the userinfo request.", false), listOf(userinfo.message, userinfo.tokenRefused))
            provider.on(USERINFO) { exchange, _ -> answer(exchange, 403, mapOf("error" to "insufficient_scope")) }
            assertFalse(refused(transient = false) { client.userinfo("fake-access-token-1", timeout) }.tokenRefused)
            provider.on(REVOKE) { exchange, _ -> answer(exchange, 400, mapOf("error" to "invalid_grant")) }
            val revoke = refused(transient = false) { client.revoke("fake-refresh-token-0", timeout) }
            assertEquals(listOf("The provider answered 400 (invalid_grant) to the revoke request.", false), listOf(revoke.message, revoke.tokenRefused))
        }
    }

    @Test
    fun `an answer over 64 KiB, not JSON, or not a token answer is not understood`() {
        withProvider { provider, client ->
            val padded = """{"issuer":"${provider.issuer}","padding":"${"a".repeat(1_000_000)}"}"""
            provider.on(DISCOVERY) { exchange, _ -> answer(exchange, 200, padded) }
            assertEquals("The provider's answer to the discovery request is too large.", refused(transient = false) { client.endpoints(timeout) }.message)
            provider.on(DISCOVERY) { exchange, _ -> answer(exchange, 200, provider.discovery) }
            val tokens = mapOf("access_token" to "fake-access-token-1", "token_type" to "Bearer", "refresh_token" to "fake-refresh-token-1")
            val bad = listOf<Pair<String, Any>>(
                "text/html" to "<html>sign in</html>",
                "application/json" to "[]",
                "application/json" to """{"access_token":"a","access_token":"b","token_type":"Bearer","refresh_token":"c"}""",
                "application/json" to """{"access_token":"a","token_type":"Bearer","refresh_token":"c"} {}""",
                "application/json" to tokens - "refresh_token",
                "application/json" to tokens - "access_token",
                "application/json" to tokens - "token_type",
                "application/json" to tokens + ("token_type" to "mac"),
                "application/json" to tokens + ("access_token" to "has space"),
                "application/json" to tokens + ("access_token" to "x".repeat(1025)),
                "application/json" to tokens + ("refresh_token" to 1),
                "application/json" to tokens + ("access_token" to "a\"b"),
            )
            for ((type, body) in bad) {
                provider.on(TOKEN) { exchange, _ -> answer(exchange, 200, body, type) }
                refused(transient = false) { client.refresh("fake-refresh-token-0", timeout) }
            }
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 200, tokens + ("token_type" to "bearer")) }
            refused(transient = false) { client.exchangeCode("fake-code", "fake-verifier", timeout) }
            val refreshed = client.refresh("fake-refresh-token-0", timeout)
            assertEquals("fake-access-token-1", refreshed.accessToken)
            assertEquals("fake-refresh-token-1", refreshed.refreshToken)
            assertNull(refreshed.idToken)
            provider.on(TOKEN) { exchange, _ -> answer(exchange, 200, tokens + ("id_token" to "x.y.z")) }
            assertNull(client.refresh("fake-refresh-token-0", timeout).idToken)
            assertFalse("fake" in refreshed.toString(), refreshed.toString())
            provider.on(USERINFO) { exchange, _ -> answer(exchange, 200, "[]") }
            refused(transient = false) { client.userinfo("fake-access-token-1", timeout) }
        }
    }

    @Test
    fun `token, refresh and revoke send the client's credentials as Basic and a form, and userinfo sends the access token`() {
        withProvider { provider, client ->
            val code = "fake-code+with/odd=chars"
            val tokens = client.exchangeCode(code, "fake-verifier-0123456789abcdefghijklmnopqrstuvwxyz", timeout)
            val exchange = provider.last(TOKEN)
            assertEquals("POST", exchange.method)
            assertEquals("application/x-www-form-urlencoded", exchange.headers.getFirst("Content-Type"))
            val basic = "Basic " + Base64.getEncoder().encodeToString("$CLIENT_ID:$CLIENT_SECRET".toByteArray())
            assertEquals(basic, exchange.headers.getFirst("Authorization"))
            assertTrue("fake-code%2Bwith%2Fodd%3Dchars" in exchange.body, exchange.body)
            assertEquals(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to OidcFixtures.REDIRECT_URL,
                    "code_verifier" to "fake-verifier-0123456789abcdefghijklmnopqrstuvwxyz",
                ),
                form(exchange.body),
            )
            assertFalse(CLIENT_SECRET in exchange.body)
            assertEquals("fake-access-token-1", tokens.accessToken)

            client.refresh(tokens.refreshToken, timeout)
            assertEquals(mapOf("grant_type" to "refresh_token", "refresh_token" to "fake-refresh-token-1"), form(provider.last(TOKEN).body))
            assertEquals(basic, provider.last(TOKEN).headers.getFirst("Authorization"))

            assertEquals(OidcFixtures.SUB, client.userinfo("fake-access-token-2", timeout).path("sub").asString())
            assertEquals("GET", provider.last(USERINFO).method)
            assertEquals("Bearer fake-access-token-2", provider.last(USERINFO).headers.getFirst("Authorization"))
            refused(transient = false) { client.userinfo("not a token", timeout) }
            assertEquals(1, provider.count(USERINFO))

            client.revoke("fake-refresh-token-2", timeout)
            assertEquals(mapOf("token" to "fake-refresh-token-2", "token_type_hint" to "refresh_token"), form(provider.last(REVOKE).body))
            assertEquals(basic, provider.last(REVOKE).headers.getFirst("Authorization"))
        }
    }

    @Test
    fun `the client id and secret are each form-url-encoded before Basic`() {
        FakeProvider().use { provider ->
            val client = ProviderClient(OidcFixtures.settings(provider.issuer, clientId = "odd:id é", clientSecret = "s+cr%t/="), clock)
            client.refresh("fake-refresh-token-0", timeout)
            val sent = provider.last(TOKEN).headers.getFirst("Authorization").removePrefix("Basic ")
            assertEquals("odd%3Aid+%C3%A9:s%2Bcr%25t%2F%3D", String(Base64.getDecoder().decode(sent)))
        }
    }

    @Test
    fun `keys are kept, and fetched again for an unknown kid at most once a minute`() {
        withProvider { provider, client ->
            assertEquals(OidcFixtures.key.public, client.key(KID, timeout))
            assertEquals(OidcFixtures.key.public, client.key(KID, timeout))
            assertEquals(1, provider.count(KEYS))
            provider.keys = provider.keys + OidcFixtures.jwk(OidcFixtures.otherKey.public as RSAPublicKey, "fake-key-2")
            assertNull(client.key("fake-key-2", timeout))
            clock.advance(Duration.ofSeconds(59))
            assertNull(client.key("fake-key-2", timeout))
            assertEquals(1, provider.count(KEYS))
            clock.advance(Duration.ofSeconds(1))
            assertEquals(OidcFixtures.otherKey.public, client.key("fake-key-2", timeout))
            assertEquals(2, provider.count(KEYS))
            assertNull(client.key("fake-key-3", timeout))
            assertEquals(2, provider.count(KEYS))
            clock.advance(Duration.ofSeconds(-30))
            assertNull(client.key("fake-key-3", timeout))
            assertEquals(3, provider.count(KEYS))
        }
    }

    @Test
    fun `keys that fail to load aren't kept`() {
        withProvider { provider, client ->
            provider.on(KEYS) { exchange, _ -> answer(exchange, 503, null) }
            refused(transient = true) { client.key(KID, timeout) }
            provider.on(KEYS) { exchange, _ -> answer(exchange, 200, mapOf("keys" to provider.keys), "application/jwk-set+json") }
            assertEquals(OidcFixtures.key.public, client.key(KID, timeout))
        }
    }

    @Test
    fun `only RS256 signing keys of 2048 bits or more, with e 65537 and n and e in their shortest form, are taken`() {
        val good = OidcFixtures.jwk(OidcFixtures.key.public as RSAPublicKey, "good")
        val small = OidcFixtures.rsa(1024).public as RSAPublicKey
        val three = OidcFixtures.rsa(2048, BigInteger.valueOf(3)).public as RSAPublicKey
        val n = good.getValue("n") as String
        val nBytes = Base64.getUrlDecoder().decode(n)
        val skipped = listOf(
            good + ("kid" to "ec") + ("kty" to "EC"),
            good + ("kid" to "enc") + ("use" to "enc"),
            good + ("kid" to "rs512") + ("alg" to "RS512"),
            OidcFixtures.jwk(small, "small"),
            OidcFixtures.jwk(three, "three"),
            good + ("kid" to "zero") + ("n" to Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(0) + nBytes)),
            good + ("kid" to "padded") + ("n" to Base64.getUrlEncoder().encodeToString(nBytes)),
            good + ("kid" to "e") + ("e" to "AAEAAQ"),
            good + ("kid" to "no-n") - "n",
            good - "kid",
            good + ("kid" to 1),
        )
        withProvider { provider, client ->
            provider.keys = skipped + good
            for (key in skipped) {
                val kid = key["kid"] as? String ?: continue
                clock.advance(Duration.ofMinutes(1))
                assertNull(client.key(kid, timeout), kid)
            }
            assertEquals(OidcFixtures.key.public, client.key("good", timeout))
            assertNull(client.key("ec", timeout))
        }
        withProvider { provider, client ->
            provider.keys = listOf(good, OidcFixtures.jwk(OidcFixtures.otherKey.public as RSAPublicKey, "good"))
            refused(transient = false) { client.key("good", timeout) }
            provider.keys = listOf(good)
            assertEquals(OidcFixtures.key.public, client.key("good", timeout))
        }
    }

    @Test
    fun `a key from the provider checks the ID token it signed`() {
        withProvider { provider, client ->
            val token = OidcFixtures.signed(OidcFixtures.claims(provider.issuer))
            val claims = IdToken.verify(token, { client.key(it, timeout) }, provider.issuer, CLIENT_ID, OidcFixtures.NONCE, OidcFixtures.NOW)
            assertEquals(OidcFixtures.SUB, claims.path("sub").asString())
        }
    }
}
