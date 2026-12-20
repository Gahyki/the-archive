package archive.api.auth

import archive.api.contract.Account
import archive.api.contract.Role
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OidcTest {
    private val claims = mapOf(
        "sub" to "user_123",
        "email" to "premium@example.com",
        "email_verified" to true,
        Oidc.ROLE_CLAIM to "premium",
        "iss" to "https://app.gahyki.com",
    )

    @Test
    fun `an ID token's sub, email and role become the account`() {
        assertEquals(Account("user_123", "premium@example.com", Role.PREMIUM), Oidc.accountFrom(claims))
        assertEquals(Role.MEMBER, Oidc.accountFrom(claims + (Oidc.ROLE_CLAIM to "member"))?.role)
    }

    @Test
    fun `a missing claim, an unverified email or an unknown role is refused`() {
        for (bad in listOf(
            claims - Oidc.ROLE_CLAIM,
            claims + (Oidc.ROLE_CLAIM to "admin"),
            claims + (Oidc.ROLE_CLAIM to "Owner"),
            claims + (Oidc.ROLE_CLAIM to listOf("owner")),
            claims + ("sub" to ""),
            claims + ("sub" to "a\u0000b"),
            claims - "sub",
            claims + ("sub" to 123),
            claims + ("email" to "not-an-email"),
            claims + ("email" to "a%b@example.com"),
            claims + ("sub" to "x".repeat(256)),
            claims + ("sub" to "a\u0085b"),
            claims - "email_verified",
            claims + ("email_verified" to false),
            claims + ("email_verified" to "true"),
            null,
            "owner",
        )) {
            assertNull(Oidc.accountFrom(bad), bad.toString())
        }
    }
}
