package archive.api.http

import archive.api.contract.ErrorCode
import jakarta.servlet.DispatcherType
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Errors that reach the servlet container's /error page get the same generic ApiError, never Spring's default.
 * A request for /error itself is an unknown path.
 */
@RestController
class FallbackErrorController(private val errors: ErrorWriter) : ErrorController {
    @RequestMapping("/error")
    fun error(request: HttpServletRequest, response: HttpServletResponse) {
        val status = if (request.dispatcherType == DispatcherType.ERROR) {
            (request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int) ?: 500
        } else {
            404
        }
        when {
            status == 404 || status == 405 -> errors.write(response, 404, ErrorCode.NOT_FOUND, "Not found.")
            status == 413 -> errors.write(response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.")
            status in 400..499 -> errors.write(response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            else -> errors.write(response, 500, ErrorCode.INTERNAL, "Something went wrong.")
        }
    }
}
