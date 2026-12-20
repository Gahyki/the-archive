package archive.api.testing

import archive.api.auth.AccountResolver
import archive.api.auth.Refusal
import archive.api.auth.Resolution
import archive.api.contract.Account
import archive.api.contract.Role
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

/** Accounts for tests, picked per request with the X-Test-Account header (test code only, never shipped). */
object TestAccounts {
    const val HEADER = "X-Test-Account"

    val OWNER = Account("test:owner", "owner@example.com", Role.OWNER)
    val PREMIUM = Account("test:premium", "premium@example.com", Role.PREMIUM)
    val OTHER_PREMIUM = Account("test:premium-2", "premium2@example.com", Role.PREMIUM)
    val MEMBER = Account("test:member", "member@example.com", Role.MEMBER)

    private val bySub = listOf(OWNER, PREMIUM, OTHER_PREMIUM, MEMBER).associateBy { it.sub }

    /** The web app's origin in tests (ARCHIVE_WEB_ORIGINS in ApiHttpTest). */
    const val WEB_ORIGIN = "http://127.0.0.1:4300"

    /** Headers for a call as this account; add origin = true for POST, PUT, PATCH and DELETE. */
    fun headers(account: Account, origin: Boolean = false): Map<String, String> =
        mapOf(HEADER to account.sub) + if (origin) mapOf("Origin" to WEB_ORIGIN) else emptyMap()

    val resolver = AccountResolver { request ->
        request.getHeader(HEADER)?.let(bySub::get)?.let { Resolution.SignedIn(it) }
            ?: Resolution.Refused(Refusal.NO_CREDENTIALS)
    }
}

@TestConfiguration(proxyBeanMethods = false)
class TestAccountsConfig {
    @Bean
    @Primary
    fun testAccountResolver(): AccountResolver = TestAccounts.resolver
}
