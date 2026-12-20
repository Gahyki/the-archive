package archive.api.http

import archive.api.contract.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter

/**
 * CSRF guard: browsers send Origin on every POST, PUT, PATCH and DELETE, so
 * those must carry one of the app's origins. Requests without one are
 * refused. Spring Security's token CSRF is off; this check replaces it.
 */
class OriginCheck(allowedOrigins: List<String>, private val errors: ErrorWriter) : OncePerRequestFilter() {
    private val allowed = allowedOrigins.toSet()

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.method in SAFE_METHODS) {
            chain.doFilter(request, response)
            return
        }
        val origins = request.getHeaders("Origin").toList()
        if (origins.size == 1 && origins[0] in allowed) {
            chain.doFilter(request, response)
            return
        }
        errors.write(response, 403, ErrorCode.ORIGIN_REFUSED, "This request must come from the Archive app.")
    }

    private companion object {
        val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
    }
}

/** Cache-Control: no-store on every api answer; a route may set its own (status does). */
class NoStore : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        response.setHeader("Cache-Control", "no-store")
        chain.doFilter(request, response)
    }
}
