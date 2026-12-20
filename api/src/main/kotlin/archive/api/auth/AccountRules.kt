package archive.api.auth

import archive.api.contract.Account
import archive.api.contract.Role
import archive.grant.GrantValues

/**
 * The one shape check for an account, whichever sign-in made it, as the
 * contract's Account: a sub a grant can carry (1 to 255 characters, no
 * control characters) and an email the web's z.email() takes.
 */
object AccountRules {
    /** zod's email pattern, which web/src/contract/accounts.ts checks /api/me with. */
    private val EMAIL = Regex("""^(?:[A-Za-z0-9_'+\-]+\.)*[A-Za-z0-9_'+\-]*[A-Za-z0-9_+-]@(?:[A-Za-z0-9][A-Za-z0-9\-]*\.)+[A-Za-z]{2,}$""")

    /** The account, or null when the sub or the email doesn't fit. */
    fun account(sub: String, email: String, role: Role): Account? =
        if (GrantValues.isText(sub) && EMAIL.matches(email)) Account(sub, email, role) else null
}
