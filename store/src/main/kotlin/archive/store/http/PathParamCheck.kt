package archive.store.http

import archive.store.contract.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * A path with ';' is a 400 before any other filter: Spring Security's first one decodes path parameters, and its error
 * for a bad escape in one quotes the caller's text (a grant, say). The firewall refuses ';' anyway. Not logged.
 */
class PathParamCheck(private val errors: ErrorWriter) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (';' in request.requestURI) {
            errors.write(request, response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            return
        }
        chain.doFilter(request, response)
    }
}
