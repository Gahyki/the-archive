package archive.api.http

import archive.api.contract.ErrorCode
import jakarta.servlet.FilterChain
import jakarta.servlet.ReadListener
import jakarta.servlet.ServletInputStream
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletRequestWrapper
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.filter.OncePerRequestFilter
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.Charset

/** JSON bodies are at most 64 KiB: refused up front by Content-Length, and cut off when a body without one runs over. */
class BodyLimit(private val errors: ErrorWriter) : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.contentLengthLong > MAX_BYTES) {
            errors.write(response, 413, ErrorCode.PAYLOAD_TOO_LARGE, "The request body is too large.")
            return
        }
        chain.doFilter(LimitedRequest(request), response)
    }

    class TooLarge : IOException("The request body is too large.")

    private class LimitedRequest(request: HttpServletRequest) : HttpServletRequestWrapper(request) {
        private val stream by lazy { LimitedStream(request.inputStream) }

        private val limitedReader by lazy { BufferedReader(InputStreamReader(stream, Charset.forName(characterEncoding ?: "UTF-8"))) }

        override fun getInputStream(): ServletInputStream = stream

        override fun getReader(): BufferedReader = limitedReader
    }

    private class LimitedStream(private val inner: ServletInputStream) : ServletInputStream() {
        private var count = 0L

        override fun read(): Int {
            val value = inner.read()
            if (value >= 0) {
                count(1)
            }
            return value
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val read = inner.read(buffer, offset, length)
            if (read > 0) {
                count(read)
            }
            return read
        }

        private fun count(bytes: Int) {
            count += bytes
            if (count > MAX_BYTES) {
                throw TooLarge()
            }
        }

        override fun isFinished() = inner.isFinished

        override fun isReady() = inner.isReady

        override fun setReadListener(listener: ReadListener) = inner.setReadListener(listener)
    }

    companion object {
        const val MAX_BYTES = 64L * 1024

        fun isTooLarge(error: Throwable): Boolean = generateSequence(error) { it.cause }.any { it is TooLarge }
    }
}
