package archive.api

import archive.api.http.ApiErrors
import archive.api.http.ErrorWriter
import archive.api.http.FallbackErrorController
import archive.api.testing.TestJson
import jakarta.servlet.DispatcherType
import jakarta.servlet.RequestDispatcher
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.CannotGetJdbcConnectionException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.web.method.annotation.ExceptionHandlerMethodResolver
import kotlin.test.Test
import kotlin.test.assertEquals

/** Which handler each error reaches; DatabaseDownHttpTest shows the answer over HTTP. */
class ApiErrorsTest {
    private val handlers = ExceptionHandlerMethodResolver(ApiErrors::class.java)

    @Test
    fun `a database that doesn't answer is database_unavailable, however the failure surfaces`() {
        val down = listOf(
            CannotGetJdbcConnectionException("no connection in time"),
            CannotCreateTransactionException("no connection for a transaction"),
            DataAccessResourceFailureException("connection lost"),
        )
        for (error in down) {
            assertEquals("databaseUnavailable", handlers.resolveMethodByThrowable(error)?.name, error.javaClass.simpleName)
        }
        assertEquals("unexpected", handlers.resolveMethodByThrowable(IllegalStateException("a bug"))?.name)
    }

    @Test
    fun `the error page answers by the container's status, and a request for it is not found`() {
        val controller = FallbackErrorController(ErrorWriter(TestJson.mapper))
        fun answer(dispatch: DispatcherType, status: Int?): String {
            val request = MockHttpServletRequest("GET", "/error").apply {
                dispatcherType = dispatch
                status?.let { setAttribute(RequestDispatcher.ERROR_STATUS_CODE, it) }
            }
            val response = MockHttpServletResponse()
            controller.error(request, response)
            return "${response.status} ${response.contentAsString}"
        }
        assertEquals("""413 {"error":{"code":"payload_too_large","message":"The request body is too large."}}""", answer(DispatcherType.ERROR, 413))
        assertEquals("""404 {"error":{"code":"not_found","message":"Not found."}}""", answer(DispatcherType.ERROR, 405))
        assertEquals("""400 {"error":{"code":"invalid_request","message":"Check what you sent."}}""", answer(DispatcherType.ERROR, 431))
        assertEquals("""500 {"error":{"code":"internal","message":"Something went wrong."}}""", answer(DispatcherType.ERROR, null))
        assertEquals("""404 {"error":{"code":"not_found","message":"Not found."}}""", answer(DispatcherType.REQUEST, null))
        assertEquals("""404 {"error":{"code":"not_found","message":"Not found."}}""", answer(DispatcherType.REQUEST, 500))
    }
}
