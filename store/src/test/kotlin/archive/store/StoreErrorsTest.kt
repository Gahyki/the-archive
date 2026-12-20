package archive.store

import archive.store.http.ErrorWriter
import archive.store.http.StoreErrors
import archive.store.testing.TestStore
import org.apache.catalina.connector.ClientAbortException
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.http.converter.HttpMessageNotWritableException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.context.request.async.AsyncRequestNotUsableException
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A client that went away partway through a JSON answer (BlobInfo, /health). The store's file answers end quietly in BlobRoutes. */
@ExtendWith(OutputCaptureExtension::class)
class StoreErrorsTest {
    @Test
    fun `a client that went away gets nothing more written, and nothing is logged`(output: CapturedOutput) {
        val errors = StoreErrors(ErrorWriter(TestStore.JSON))
        val from = output.all.length
        for (gone in listOf(
            HttpMessageNotWritableException(
                "Could not write JSON",
                AsyncRequestNotUsableException("ServletOutputStream failed to write", ClientAbortException(IOException("Connection reset by peer"))),
            ),
            ClientAbortException(IOException("Broken pipe")),
            AsyncRequestNotUsableException("Response not usable after response errors."),
        )) {
            val response = MockHttpServletResponse()
            errors.unexpected(gone, MockHttpServletRequest("GET", "/health"), response)
            assertEquals(200, response.status, gone.toString())
            assertEquals(0, response.contentAsByteArray.size, gone.toString())
        }
        assertFalse("Unhandled store error" in output.all.substring(from), output.all.substring(from))

        val bug = MockHttpServletResponse()
        errors.unexpected(IllegalStateException("a bug"), MockHttpServletRequest("GET", "/health"), bug)
        assertEquals(500, bug.status)
        assertTrue("Unhandled store error" in output.all.substring(from), "a real fault is still logged")
    }
}
