package archive.store

import archive.store.contract.ErrorCode
import archive.store.http.ErrorWriter
import archive.store.testing.TestStore
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** An error that comes after an answer set a file's headers goes out without them. */
class ErrorWriterTest {
    @Test
    fun `a file's length, range, ETag and name are cleared, and the error's own headers set`() {
        val response = MockHttpServletResponse()
        response.setContentLengthLong(200_580)
        response.setHeader("Content-Range", "bytes 150000-200579/200580")
        response.setHeader("Accept-Ranges", "bytes")
        response.setHeader("ETag", "\"x-original-200580\"")
        response.setHeader("Content-Disposition", "inline; filename=\"Long.pdf\"")
        ErrorWriter(TestStore.JSON).write(response, 416, ErrorCode.INVALID_REQUEST, "That range is past the end of the file.", headers = mapOf("Content-Range" to "bytes */200580"))
        assertEquals(416, response.status)
        for (name in listOf("Accept-Ranges", "ETag", "Content-Disposition")) {
            assertNull(response.getHeader(name), name)
        }
        assertEquals("bytes */200580", response.getHeader("Content-Range"))
        assertEquals(-1, response.contentLengthLong)
        assertEquals("no-store", response.getHeader("Cache-Control"))
    }
}
