package archive.store.http

import archive.store.contract.ErrorCode
import jakarta.servlet.RequestDispatcher
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.apache.catalina.connector.ClientAbortException
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.boot.webmvc.error.ErrorController
import org.springframework.security.web.firewall.RequestRejectedException
import org.springframework.web.HttpMediaTypeException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingRequestValueException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

/** Every error becomes a generic ApiError. Unknown errors (whose messages may hold paths) are only logged. */
@RestControllerAdvice
class StoreErrors(private val errors: ErrorWriter) {
    private val log = LoggerFactory.getLogger(StoreErrors::class.java)

    /** A refusal the caller caused (4xx) is not logged, whatever its cause: a chunk that stopped arriving among them. */
    @ExceptionHandler(StoreException::class)
    fun store(error: StoreException, request: HttpServletRequest, response: HttpServletResponse) {
        if (error.cause != null && error.status >= 500) {
            log.warn("Store request refused ({}).", error.code.wire, error.cause)
        }
        errors.write(request, response, error.status, error.code, error.publicMessage, error.headers)
    }

    @ExceptionHandler(
        HttpMediaTypeException::class,
        MissingRequestValueException::class,
        MethodArgumentTypeMismatchException::class,
        InvalidParameterException::class,
    )
    fun badRequest(error: Exception, request: HttpServletRequest, response: HttpServletResponse) =
        errors.write(request, response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")

    @ExceptionHandler(NoHandlerFoundException::class, NoResourceFoundException::class, HttpRequestMethodNotSupportedException::class)
    fun noRoute(error: Exception, request: HttpServletRequest, response: HttpServletResponse) = errors.noRoute(request, response)

    @ExceptionHandler(Exception::class)
    fun unexpected(error: Exception, request: HttpServletRequest, response: HttpServletResponse) {
        val causes = generateSequence(error as Throwable) { it.cause }
        // The client went away partway through the answer: no one to answer. Not logged.
        if (causes.any { it is ClientAbortException || it is AsyncRequestNotUsableException }) {
            return
        }
        // A header or query value the firewall refuses once a route reads it. Not logged: it may be a grant.
        if (causes.any { it is RequestRejectedException }) {
            errors.write(request, response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            return
        }
        log.error("Unhandled store error.", error)
        errors.write(request, response, 500, ErrorCode.INTERNAL, "Something went wrong.")
    }
}

/** Errors that reach the container's /error page get the same generic ApiError. */
@RestController
class FallbackErrorController(private val errors: ErrorWriter) : ErrorController {
    @RequestMapping("/error")
    fun error(request: HttpServletRequest, response: HttpServletResponse) {
        val status = (request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE) as? Int) ?: 500
        when {
            status == 404 || status == 405 -> errors.noRoute(request, response)
            status == 413 -> errors.write(request, response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "That is too large.")
            status in 400..499 -> errors.write(request, response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            else -> errors.write(request, response, 500, ErrorCode.INTERNAL, "Something went wrong.")
        }
    }
}
