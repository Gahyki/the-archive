package archive.api.auth

import archive.api.contract.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** Both sign-ins take the same accounts: the contract's Account, whose email the web checks with zod's z.email(). */
class AccountRulesTest {
    private fun oidc(email: String) =
        Oidc.accountFrom(mapOf("sub" to "user_1", "email" to email, "email_verified" to true, Oidc.ROLE_CLAIM to "owner"))

    @Test
    fun `local sign-in and OIDC agree on every email`() {
        for (email in listOf("owner@example.com", "first.last+tag@mail.example.com", "o'neil@example.com", "a_b-c@sub-domain.example.org")) {
            assertEquals(email, DevAccounts.parse("$email:owner").email, email)
            assertEquals(email, oidc(email)?.email, email)
        }
        for (email in listOf(
            "a%b@example.com",
            "a@b",
            "a@example.c",
            "a@example.123",
            "a..b@example.com",
            ".a@example.com",
            "a.@example.com",
            "a@-example.com",
            "a b@example.com",
            "a@@example.com",
        )) {
            assertFailsWith<IllegalArgumentException>(email) { DevAccounts.parse("$email:owner") }
            assertNull(oidc(email), email)
        }
    }

    @Test
    fun `a sub is 1 to 255 characters without control characters, as grants need`() {
        assertEquals("x".repeat(255), AccountRules.account("x".repeat(255), "owner@example.com", Role.OWNER)?.sub)
        for (sub in listOf("", "x".repeat(256), "a\u0000b", "a\u007fb", "a\u0085b")) {
            assertNull(AccountRules.account(sub, "owner@example.com", Role.OWNER), sub)
        }
    }
}
