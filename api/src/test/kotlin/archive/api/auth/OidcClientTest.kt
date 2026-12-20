package archive.api.auth

import archive.api.contract.Role
import archive.grant.TestClock
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OidcClientTest {
    private fun client(redirectUrl: String): OidcClient {
        val settings = OidcSettings("https://app.gahyki.com/api/oauth2", "archive", OidcFixtures.CLIENT_SECRET, redirectUrl, ByteArray(32) { 7 })
        return OidcClient(settings, ProviderClient(settings, TestClock()))
    }

    @Test
    fun `over https both cookies are __Host-, Secure, HttpOnly, SameSite=Lax and Path=slash with no Domain`() {
        val client = client("https://archive.gahyki.com/api/auth/callback")
        assertEquals("__Host-archive-signin=v; Max-Age=600; Path=/; HttpOnly; SameSite=Lax; Secure", client.set(client.state, "v", OidcClient.STATE_MAX_AGE))
        assertEquals("__Host-archive-session=v; Max-Age=86400; Path=/; HttpOnly; SameSite=Lax; Secure", client.set(client.session, "v", OidcClient.SESSION_MAX_AGE))
        assertEquals("__Host-archive-session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax; Secure", client.clear(client.session))
    }

    @Test
    fun `over http on loopback the names lose __Host- and the cookies lose Secure`() {
        val client = client(OidcFixtures.REDIRECT_URL)
        assertEquals("archive-signin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax", client.clear(client.state))
        assertEquals("archive-session=v; Max-Age=86400; Path=/; HttpOnly; SameSite=Lax", client.set(client.session, "v", OidcClient.SESSION_MAX_AGE))
        assertEquals(4, Cookies.clearAll().size)
        assertEquals(Cookies.clearAll().toSet(), (listOf(client("https://archive.gahyki.com/api/auth/callback"), client).flatMap { listOf(it.clear(it.state), it.clear(it.session)) }).toSet())
    }

    @Test
    fun `the state and session cookies have their own keys, and their payloads go round, with no token in toString`() {
        val client = client(OidcFixtures.REDIRECT_URL)
        val session = Session("user_123", "premium@example.com", Role.PREMIUM, "fake-refresh-token-1", 1_000, 1_200)
        val value = client.session.seal(session.toJson())
        assertNull(client.state.open(value))
        val back = assertNotNull(Session.from(client.session.open(value)))
        assertEquals(listOf("user_123", "premium@example.com", "fake-refresh-token-1"), listOf(back.sub, back.email, back.refreshToken))
        assertEquals(listOf(1_000L, 1_200L), listOf(back.signedInAt, back.roleReadAt))
        assertFalse("fake-refresh-token" in back.toString())
        val started = SignInState("fake-state", "fake-nonce", "fake-verifier", 1_000)
        val state = assertNotNull(SignInState.from(client.state.open(client.state.seal(started.toJson()))))
        assertEquals(listOf("fake-state", "fake-nonce", "fake-verifier"), listOf(state.state, state.nonce, state.verifier))
        assertFalse(listOf("fake-state", "fake-nonce", "fake-verifier").any { it in state.toString() })
    }

    @Test
    fun `a payload missing a field, with a field of the wrong type, or an unknown role is no session`() {
        val good = Session("user_123", "premium@example.com", Role.PREMIUM, "fake-refresh-token-1", 1_000, 1_200).toJson()
        for (name in listOf("sub", "email", "role", "rt", "signedInAt", "roleReadAt")) {
            assertNull(Session.from(good.deepCopy().also { it.remove(name) }), name)
            assertNull(Session.from(good.deepCopy().put(name, true)), name)
        }
        assertNull(Session.from(good.deepCopy().put("role", "admin")))
        assertNull(Session.from(good.deepCopy().put("signedInAt", 1.5)))
        assertNull(SignInState.from(SignInState("s", "n", "v", 1).toJson().also { it.remove("verifier") }))
    }

    @Test
    fun `sessions end 24 hours after sign-in, and a role is fresh for 5 minutes`() {
        val clock = TestClock()
        val at = clock.now.epochSecond
        val session = Session("user_123", "premium@example.com", Role.PREMIUM, "fake-refresh-token-1", at, at)
        assertTrue(session.isRoleFresh(clock.now.plus(Duration.ofMinutes(5)).minusSeconds(1)))
        assertFalse(session.isRoleFresh(clock.now.plus(Duration.ofMinutes(5))))
        assertFalse(session.isRoleFresh(clock.now.minusSeconds(1)))
        assertFalse(session.hasEnded(clock.now.plus(Duration.ofHours(24)).minusSeconds(1)))
        assertTrue(session.hasEnded(clock.now.plus(Duration.ofHours(24))))
        assertEquals(Duration.ofHours(23), session.maxAge(clock.now.plus(Duration.ofHours(1))))
        val started = SignInState("s", "n", "v", at)
        assertTrue(started.isLive(clock.now.plus(Duration.ofMinutes(10)).minusSeconds(1)))
        assertFalse(started.isLive(clock.now.plus(Duration.ofMinutes(10))))
        assertFalse(started.isLive(clock.now.minusSeconds(61)))
    }

    @Test
    fun `claims become the map accountFrom reads`() {
        val node = JsonMapper.builder().build().readTree("""{"sub":"user_123","email":"premium@example.com","email_verified":true,"role":"premium","n":1}""") as ObjectNode
        val claims = OidcClient.claims(node)
        assertEquals(true, claims["email_verified"])
        assertEquals("premium", claims["role"])
        assertEquals(Role.PREMIUM, Oidc.accountFrom(claims)?.role)
        assertNull(Oidc.accountFrom(OidcClient.claims(node.deepCopy().put("email_verified", "true"))))
    }
}
