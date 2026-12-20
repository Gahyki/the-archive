package archive.api.http

import archive.api.contract.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.web.firewall.RequestRejectedException
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Reads every header name and value first, so one the firewall refuses is a 400 before any route runs. Not logged:
 * it is the caller's own text. Cookie is left out: the api reads only its own cookies, as Tomcat parses them
 * (getCookies, which the firewall doesn't check), and a browser's cookie in UTF-8 reads as C1 controls.
 */
class HeaderCheck(private val errors: ErrorWriter) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        try {
            for (name in request.headerNames) {
                if (!name.equals("Cookie", ignoreCase = true)) {
                    request.getHeaders(name).asIterator().forEachRemaining { }
                }
            }
        } catch (_: RequestRejectedException) {
            errors.write(response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            return
        }
        chain.doFilter(request, response)
    }
}
