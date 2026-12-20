package archive.api

import archive.api.http.BodyLimit
import archive.api.http.ErrorWriter
import archive.api.testing.TestJson
import jakarta.servlet.http.HttpServlet
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The 64 KiB limit holds for a body without a Content-Length, whichever way it is read. */
class BodyLimitTest {
    private val limit = BodyLimit(ErrorWriter(TestJson.mapper))

    private fun chunked(size: Int) = object : MockHttpServletRequest("POST", "/api/folders") {
        override fun getContentLength() = -1

        override fun getContentLengthLong() = -1L
    }.apply {
        contentType = "application/json"
        characterEncoding = "UTF-8"
        setContent(ByteArray(size) { 'a'.code.toByte() })
    }

    /** Reads the body the given way and returns how many bytes or characters came out. */
    private fun read(size: Int, way: (HttpServletRequest) -> Int): Int {
        var length = -1
        val chain = MockFilterChain(object : HttpServlet() {
            override fun service(request: HttpServletRequest, response: HttpServletResponse) {
                length = way(request)
            }
        })
        limit.doFilter(chunked(size), MockHttpServletResponse(), chain)
        return length
    }

    private val ways = listOf<(HttpServletRequest) -> Int>(
        { it.inputStream.readAllBytes().size },
        { it.reader.readText().length },
    )

    @Test
    fun `the stream and the reader both stop past 64 KiB`() {
        for ((index, way) in ways.withIndex()) {
            assertFailsWith<BodyLimit.TooLarge>("way $index") { read(100_000, way) }
        }
    }

    @Test
    fun `a body under the limit reads whole either way`() {
        for (way in ways) {
            assertEquals(1_000, read(1_000, way))
        }
    }
}
