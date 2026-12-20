package archive.api.http

import archive.api.auth.AccountResolver
import archive.api.auth.Resolution
import archive.api.contract.Account
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.authentication.AbstractAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.filter.OncePerRequestFilter

/** The signed-in account, as Spring Security holds it. Whether Archive admits it is AccessPolicy.admits. */
class AccountAuthentication(val account: Account) : AbstractAuthenticationToken(emptyList()) {
    init {
        isAuthenticated = true
    }

    override fun getCredentials(): Any? = null

    override fun getPrincipal(): Any = account
}

/**
 * Asks the AccountResolver who is calling and records the answer for the authorization rules. Its cookies go
 * on the answer before anything else runs, so an error answer keeps them too (ErrorWriter resets only the body).
 */
class AccountFilter(private val resolver: AccountResolver) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val resolution = resolver.resolve(request)
        resolution.cookies.forEach { response.addHeader("Set-Cookie", it) }
        if (resolution is Resolution.SignedIn) {
            val context = SecurityContextHolder.createEmptyContext()
            context.authentication = AccountAuthentication(resolution.account)
            SecurityContextHolder.setContext(context)
        }
        try {
            chain.doFilter(request, response)
        } finally {
            SecurityContextHolder.clearContext()
        }
    }
}
