package archive.grant

import archive.grant.GrantFixtures.NOW
import archive.grant.GrantFixtures.NOW_SECONDS
import archive.grant.GrantFixtures.fields
import archive.grant.GrantFixtures.pair
import archive.grant.GrantFixtures.signed
import archive.grant.GrantFixtures.token
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GrantCheckerTest {
    private val checker = GrantChecker(pair.public)
    private val tolerance = Grants.CLOCK_TOLERANCE_SECONDS

    private fun at(offsetSeconds: Long): Instant = NOW.plusSeconds(offsetSeconds)

    private fun refused(token: String, action: GrantAction, now: Instant = NOW): GrantRefusal =
        assertFailsWith<GrantRefusal> { checker.check(token, action, now) }

    @Test
    fun `a grant the api signs passes for its own action`() {
        for (action in GrantAction.entries) {
            assertEquals(GrantFixtures.claims(action), checker.check(token(action), action, NOW))
        }
    }

    @Test
    fun `a grant for one action opens nothing else`() {
        for (action in GrantAction.entries) {
            for (other in GrantAction.entries - action) {
                assertEquals(GrantProblem.WRONG_ACTION, refused(token(action), other).problem, "$action as $other")
            }
        }
    }

    @Test
    fun `expired grants pass until the clock tolerance runs out`() {
        val view = token(GrantAction.VIEW)
        val ttl = GrantAction.VIEW.ttlSeconds
        assertEquals(GrantAction.VIEW, checker.check(view, GrantAction.VIEW, at(ttl + tolerance - 1)).action)
        for (late in listOf(ttl + tolerance, ttl + tolerance + 1, 10 * ttl)) {
            val refusal = refused(view, GrantAction.VIEW, at(late))
            assertEquals(GrantProblem.EXPIRED, refusal.problem, "$late s after issue")
            assertEquals(NOW_SECONDS, refusal.iat)
        }
    }

    @Test
    fun `a grant issued later than the clock passes up to the clock tolerance`() {
        val delete = token(GrantAction.DELETE)
        assertEquals(GrantAction.DELETE, checker.check(delete, GrantAction.DELETE, at(-tolerance)).action)
        for (early in listOf(tolerance + 1, tolerance + 5, 10 * tolerance)) {
            val refusal = refused(delete, GrantAction.DELETE, at(-early))
            assertEquals(GrantProblem.ISSUED_LATER, refusal.problem, "$early s before issue")
            assertEquals(NOW_SECONDS, refusal.iat)
        }
    }

    @Test
    fun `a grant that lives longer than its action's TTL, or not at all, is refused even when signed`() {
        val ttl = GrantAction.DELETE.ttlSeconds
        val tooLong = token(GrantAction.DELETE, exp = NOW_SECONDS + ttl + 1)
        assertEquals(GrantProblem.LIFETIME, refused(tooLong, GrantAction.DELETE).problem)
        val viewTtl = GrantAction.VIEW.ttlSeconds
        val backdated = token(GrantAction.VIEW, iat = NOW_SECONDS - viewTtl - 3600, exp = NOW_SECONDS + viewTtl)
        assertEquals(GrantProblem.LIFETIME, refused(backdated, GrantAction.VIEW).problem)
        assertEquals(GrantProblem.LIFETIME, refused(token(GrantAction.DELETE, exp = NOW_SECONDS), GrantAction.DELETE).problem)
        assertEquals(GrantProblem.LIFETIME, refused(token(GrantAction.DELETE, exp = NOW_SECONDS - 1), GrantAction.DELETE).problem)
    }

    @Test
    fun `another issuer or another audience is refused`() {
        assertEquals(GrantProblem.ISSUER, refused(signed(fields(GrantAction.VIEW, mapOf("iss" to "someone-else"))), GrantAction.VIEW).problem)
        assertEquals(GrantProblem.AUDIENCE, refused(signed(fields(GrantAction.VIEW, mapOf("aud" to "another-store"))), GrantAction.VIEW).problem)
    }

    @Test
    fun `the signature is checked before anything the token says`() {
        val forged = signed(fields(GrantAction.VIEW, mapOf("iss" to "someone-else")), key = GrantFixtures.otherPair.private)
        assertEquals(GrantProblem.SIGNATURE, refused(forged, GrantAction.VIEW).problem)
    }
}
