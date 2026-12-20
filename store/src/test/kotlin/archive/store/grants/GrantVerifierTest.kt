package archive.store.grants

import archive.grant.GrantAction
import archive.grant.GrantChecker
import archive.grant.GrantFixtures
import archive.grant.GrantFixtures.NOW
import archive.grant.GrantFixtures.NOW_SECONDS
import archive.grant.GrantFixtures.fields
import archive.grant.GrantFixtures.privatePem
import archive.grant.GrantFixtures.publicPem
import archive.grant.GrantFixtures.signed
import archive.grant.GrantFixtures.token
import archive.grant.Grants
import archive.grant.TestClock
import archive.grant.UploadGrant
import archive.grant.ViewGrant
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The store's side of grant checking: each GrantProblem's message and log
 * line, the declared type, and the start-up checks. Every way a token can be
 * wrong is GrantJwsTest's and GrantCheckerTest's.
 */
@ExtendWith(OutputCaptureExtension::class)
class GrantVerifierTest {
    private val tolerance = Grants.CLOCK_TOLERANCE_SECONDS
    private val invalid = "This grant is not valid."

    private class Logged(val verifier: GrantVerifier, val clock: TestClock, val logs: MutableList<String>)

    private fun verifier(clock: TestClock = TestClock()): Logged {
        val logs = mutableListOf<String>()
        return Logged(Ed25519GrantVerifier(GrantChecker(GrantFixtures.pair.public), clock, RefusalLog(clock) { logs += it }), clock, logs)
    }

    private val plain = verifier().verifier

    private fun refused(token: String?, action: GrantAction, message: String? = null, using: GrantVerifier = plain): GrantRefused {
        val refusal = assertFailsWith<GrantRefused>("$action ${token?.take(60)}") { using.verify(token, action) }
        assertEquals(401, refusal.status)
        assertEquals("grant_refused", refusal.code.wire)
        if (message != null) {
            assertEquals(message, refusal.publicMessage)
        }
        return refusal
    }

    @Test
    fun `accepts what the api signs, for each action, and returns the claims`() {
        for (action in GrantAction.entries) {
            val claims = plain.verify(token(action), action)
            assertEquals(action, claims.action)
            assertEquals(GrantFixtures.SUB, claims.envelope.sub)
        }
        val view = assertIs<ViewGrant>(plain.verify(token(GrantAction.VIEW), GrantAction.VIEW))
        assertEquals(GrantFixtures.BLOB_ID, view.blobId)
        assertEquals("Beach.mov", view.filename)
        val upload = assertIs<UploadGrant>(plain.verify(token(GrantAction.UPLOAD), GrantAction.UPLOAD))
        assertEquals(1234, upload.size)
        assertEquals("video/quicktime", upload.mime)
    }

    @Test
    fun `no grant, or no key, means no bytes`() {
        refused(null, GrantAction.VIEW, "This request needs a grant.")
        refused("", GrantAction.VIEW, "This request needs a grant.")
        refused(token(GrantAction.VIEW), GrantAction.VIEW, "Grants are not set up yet.", StoreGrants.verifierFromEnv({ null }, TestClock()))
    }

    @Test
    fun `a grant for another action says so`() {
        refused(token(GrantAction.VIEW), GrantAction.DELETE, "This grant is for a different action.")
    }

    @Test
    fun `expired grants are refused after the clock tolerance, with a hint to renew`() {
        val token = token(GrantAction.VIEW)
        val ttl = GrantAction.VIEW.ttlSeconds
        val late = verifier(TestClock(NOW.plusSeconds(ttl + tolerance - 1)))
        assertEquals(GrantAction.VIEW, late.verifier.verify(token, GrantAction.VIEW).action)
        assertEquals(emptyList(), late.logs)
        val tooLate = verifier(TestClock(NOW.plusSeconds(ttl + tolerance + 1)))
        refused(token, GrantAction.VIEW, "This grant has expired. Ask the app for a new one.", tooLate.verifier)
        val line = tooLate.logs.single()
        assertTrue("expired view grant issued 2026-12-17T12:00:00Z" in line, line)
        assertTrue("the store's clock reads 2026-12-17T12:31:01Z" in line && "the PC's clock is fast" in line, line)
    }

    @Test
    fun `a grant issued later than the store's clock, beyond the tolerance, says the PC's clock looks wrong`() {
        val within = verifier(TestClock(NOW.minusSeconds(tolerance)))
        assertEquals(GrantAction.DELETE, within.verifier.verify(token(GrantAction.DELETE), GrantAction.DELETE).action)
        assertEquals(emptyList(), within.logs)
        val slow = verifier(TestClock(NOW.minusSeconds(tolerance + 1)))
        refused(
            token(GrantAction.DELETE),
            GrantAction.DELETE,
            "This grant was issued later than the store's clock says it is now. The PC's clock looks wrong.",
            slow.verifier,
        )
        val line = slow.logs.single()
        assertTrue("a delete grant issued 2026-12-17T12:00:00Z" in line, line)
        assertTrue("the store's clock reads 2026-12-17T11:58:59Z. The PC's clock is slow" in line, line)
    }

    @Test
    fun `a grant that lives longer than its action's TTL is refused, even when signed`() {
        val tooLong = signed(fields(GrantAction.DELETE, mapOf("exp" to NOW_SECONDS + GrantAction.DELETE.ttlSeconds + 1)))
        refused(tooLong, GrantAction.DELETE, invalid)
    }

    @Test
    fun `another key, issuer or audience, alg none or garbage is refused`() {
        refused(signed(fields(GrantAction.VIEW), key = GrantFixtures.otherPair.private), GrantAction.VIEW, invalid)
        refused(signed(fields(GrantAction.VIEW, mapOf("iss" to "someone-else"))), GrantAction.VIEW, invalid)
        refused(signed(fields(GrantAction.VIEW, mapOf("aud" to "another-store"))), GrantAction.VIEW, invalid)
        val algNone = "${GrantFixtures.encode(mapOf("alg" to "none"))}.${GrantFixtures.encode(fields(GrantAction.VIEW))}."
        refused(algNone, GrantAction.VIEW, invalid)
        refused("x", GrantAction.VIEW, invalid)
    }

    @Test
    fun `claims of the wrong shape are refused, and so is a declared type the store doesn't take`() {
        refused(signed(fields(GrantAction.VIEW, mapOf("blobId" to "../../etc/passwd"))), GrantAction.VIEW, invalid)
        for (mime in listOf("text/html", "image/svg+xml")) {
            refused(signed(fields(GrantAction.UPLOAD, mapOf("mime" to mime))), GrantAction.UPLOAD, invalid)
        }
    }

    @Test
    fun `a key that is set but unusable stops the store at start-up`() {
        fun make(pem: String) = StoreGrants.verifierFromEnv(mapOf(Grants.PUBLIC_KEY_ENV to pem)::get, TestClock())
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rsaPem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(rsa.public.encoded) +
            "\n-----END PUBLIC KEY-----"
        for ((pem, message) in listOf(
            privatePem to "ARCHIVE_GRANT_PUBLIC_KEY holds a private key",
            "not a key" to "ARCHIVE_GRANT_PUBLIC_KEY is not a PEM public key",
            rsaPem to "ARCHIVE_GRANT_PUBLIC_KEY must be an Ed25519 key",
        )) {
            val error = assertFailsWith<IllegalArgumentException> { make(pem) }
            assertTrue(error.message.orEmpty().startsWith(message), error.message)
        }
        assertIs<Ed25519GrantVerifier>(make(publicPem.trim().replace("\n", "\\n")))
    }

    @Test
    fun `without a public key the log says every grant is refused`(output: CapturedOutput) {
        assertSame(RefuseEveryGrant, StoreGrants.verifierFromEnv({ null }, TestClock()))
        assertTrue("no ARCHIVE_GRANT_PUBLIC_KEY, so every grant is refused" in output.all, output.all)
        val from = output.all.length
        assertIs<Ed25519GrantVerifier>(StoreGrants.verifierFromEnv(mapOf(Grants.PUBLIC_KEY_ENV to publicPem)::get, TestClock()))
        assertFalse("every grant is refused" in output.all.substring(from))
    }

    @Test
    fun `the api's private key in the store's env stops the store, with no way to allow it`() {
        val both = mapOf(Grants.PUBLIC_KEY_ENV to publicPem, Grants.PRIVATE_KEY_ENV to privatePem)
        val envs = listOf(
            both,
            mapOf(Grants.PRIVATE_KEY_ENV to privatePem),
            both + ("ARCHIVE_STORE_ALLOW_PRIVATE_KEY" to "1"),
            both + (Grants.PRIVATE_KEY_ENV to "not even a key"),
        )
        for (env in envs) {
            val error = assertFailsWith<IllegalStateException> { StoreGrants.verifierFromEnv(env::get, TestClock()) }
            assertTrue(error.message.orEmpty().startsWith("ARCHIVE_GRANT_PRIVATE_KEY is in the store's environment. Remove it"))
            assertFalse(privatePem.lines()[1] in error.message.orEmpty())
        }
        for (blank in listOf("", "  ")) {
            assertIs<Ed25519GrantVerifier>(StoreGrants.verifierFromEnv((both + (Grants.PRIVATE_KEY_ENV to blank))::get, TestClock()))
        }
        assertSame(RefuseEveryGrant, StoreGrants.verifierFromEnv(mapOf(Grants.PUBLIC_KEY_ENV to " ")::get, TestClock()))
    }

    @Test
    fun `refusal logs say why, with the times, and never hold the token`() {
        val logged = verifier()
        val wrongKey = signed(fields(GrantAction.VIEW), key = GrantFixtures.otherPair.private)
        val wrongShape = signed(fields(GrantAction.VIEW, mapOf("blobId" to "../x")))
        val tooLong = signed(fields(GrantAction.DELETE, mapOf("exp" to NOW_SECONDS + GrantAction.DELETE.ttlSeconds + 1)))
        val otherIssuer = signed(fields(GrantAction.VIEW, mapOf("iss" to "someone-else")))
        val badMime = signed(fields(GrantAction.UPLOAD, mapOf("mime" to "text/html")))
        refused(wrongKey, GrantAction.VIEW, using = logged.verifier)
        refused(wrongShape, GrantAction.VIEW, using = logged.verifier)
        refused(tooLong, GrantAction.DELETE, using = logged.verifier)
        refused(otherIssuer, GrantAction.VIEW, using = logged.verifier)
        refused("a.b.c", GrantAction.VIEW, using = logged.verifier)
        refused(token(GrantAction.VIEW), GrantAction.DELETE, using = logged.verifier)
        val logs = logged.logs
        assertEquals(6, logs.size, logs.joinToString("\n"))
        assertTrue(logs.all { it.startsWith("Archive store: ") })
        assertTrue("signature doesn't match ARCHIVE_GRANT_PUBLIC_KEY" in logs[0] && "api's private key" in logs[0], logs[0])
        assertTrue("claims this store doesn't accept (blobId must be 32 lower-case hex characters)" in logs[1] && "same version" in logs[1], logs[1])
        assertTrue("a delete grant that lives longer than 120 s" in logs[2], logs[2])
        assertTrue("a view grant (issuer: iss is not archive-api)" in logs[3], logs[3])
        assertTrue("a view grant (malformed: the header is not base64url)" in logs[4], logs[4])
        assertTrue("a delete grant (wrong_action: a view grant, not delete)" in logs[5], logs[5])

        val mimeLogs = verifier()
        refused(badMime, GrantAction.UPLOAD, using = mimeLogs.verifier)
        val mimeLine = mimeLogs.logs.single()
        assertTrue("refused an upload grant whose claims" in mimeLine && "mime is not a type the store takes" in mimeLine, mimeLine)

        for (token in listOf(wrongKey, wrongShape, tooLong, otherIssuer, badMime)) {
            for (part in token.split('.')) {
                assertTrue((logs + mimeLogs.logs).none { part in it }, "a log line holds part of a token")
            }
        }
    }

    @Test
    fun `each kind is logged at most once a minute, so a flood of bad tokens can't fill the log`() {
        val logged = verifier()
        val wrongKey = signed(fields(GrantAction.VIEW), key = GrantFixtures.otherPair.private)
        repeat(50) {
            refused(wrongKey, GrantAction.VIEW, using = logged.verifier)
            refused("x", GrantAction.VIEW, using = logged.verifier)
        }
        assertEquals(2, logged.logs.size)
        logged.clock.now = logged.clock.now.plusSeconds(RefusalLog.INTERVAL_SECONDS).minusMillis(1)
        refused(wrongKey, GrantAction.VIEW, using = logged.verifier)
        assertEquals(2, logged.logs.size)
        logged.clock.now = logged.clock.now.plusMillis(1)
        refused(wrongKey, GrantAction.VIEW, using = logged.verifier)
        refused("x", GrantAction.VIEW, using = logged.verifier)
        assertEquals(4, logged.logs.size)
    }
}
