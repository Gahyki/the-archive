package archive.api.http

import archive.api.contract.ErrorCode
import archive.api.contract.InvalidInput
import jakarta.servlet.http.HttpServletResponse
import org.apache.catalina.connector.ClientAbortException
import org.apache.tomcat.util.http.InvalidParameterException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.web.firewall.RequestRejectedException
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.HttpMediaTypeException
import org.springframework.web.HttpRequestMethodNotSupportedException
import org.springframework.web.bind.MissingRequestValueException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import org.springframework.web.method.annotation.HandlerMethodValidationException
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException
import org.springframework.web.servlet.NoHandlerFoundException
import org.springframework.web.servlet.resource.NoResourceFoundException

/** Every error a route throws becomes an ApiError. Unknown errors are logged here and answered generically. */
@RestControllerAdvice
class ApiErrors(private val errors: ErrorWriter) {
    private val log = LoggerFactory.getLogger(ApiErrors::class.java)

    @ExceptionHandler(ApiException::class)
    fun api(error: ApiException, response: HttpServletResponse) =
        errors.write(response, error.status, error.code, error.message ?: "Something went wrong.")

    @ExceptionHandler(InvalidInput::class)
    fun invalidInput(error: InvalidInput, response: HttpServletResponse) =
        errors.write(response, 400, ErrorCode.INVALID_REQUEST, error.message ?: "Check what you sent.")

    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(error: HttpMessageNotReadableException, response: HttpServletResponse) {
        if (BodyLimit.isTooLarge(error)) {
            errors.write(response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.")
        } else {
            errors.write(response, 400, ErrorCode.INVALID_REQUEST, "The request body could not be read.")
        }
    }

    @ExceptionHandler(
        HttpMediaTypeException::class,
        MissingRequestValueException::class,
        MethodArgumentTypeMismatchException::class,
        HandlerMethodValidationException::class,
    )
    fun badRequest(error: Exception, response: HttpServletResponse) =
        errors.write(response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")

    /** A query or form Tomcat can't read (413 for a form over the limit). Not logged: its message quotes the parts. */
    @ExceptionHandler(InvalidParameterException::class)
    fun unreadableParameters(error: InvalidParameterException, response: HttpServletResponse) {
        if (error.errorCode == 413) {
            errors.write(response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.")
        } else {
            errors.write(response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
        }
    }

    @ExceptionHandler(NoHandlerFoundException::class, NoResourceFoundException::class, HttpRequestMethodNotSupportedException::class)
    fun notFound(error: Exception, response: HttpServletResponse) =
        errors.write(response, 404, ErrorCode.NOT_FOUND, "Not found.")

    /** Postgres didn't answer (down, or not reachable in time): 503, and one line in the log, no stack trace. */
    @ExceptionHandler(DataAccessResourceFailureException::class, CannotCreateTransactionException::class)
    fun databaseUnavailable(error: Exception, response: HttpServletResponse) {
        log.warn("The database didn't answer ({}).", generateSequence(error as Throwable) { it.cause }.last().javaClass.simpleName)
        errors.write(response, 503, ErrorCode.DATABASE_UNAVAILABLE, "Archive's database isn't answering. Try again in a moment.")
    }

    @ExceptionHandler(Exception::class)
    fun unexpected(error: Exception, response: HttpServletResponse) {
        val causes = generateSequence(error as Throwable) { it.cause }
        // The client went away partway through the answer (a cancelled fetch, a closed tab): no one to answer. Not logged.
        if (causes.any { it is ClientAbortException || it is AsyncRequestNotUsableException }) {
            return
        }
        if (BodyLimit.isTooLarge(error)) {
            errors.write(response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.")
            return
        }
        // A POSTed form's parameter name the firewall refuses: Spring reads the form for any @RequestBody route. Not logged.
        if (causes.any { it is RequestRejectedException }) {
            errors.write(response, 400, ErrorCode.INVALID_REQUEST, "Check what you sent.")
            return
        }
        log.error("Unhandled api error.", error)
        errors.write(response, 500, ErrorCode.INTERNAL, "Something went wrong.")
    }
}
