package archive.store.http

import archive.store.contract.ApiError
import archive.store.contract.ErrorCode
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import tools.jackson.databind.json.JsonMapper

/**
 * Writes an ApiError straight to the response, with the headers every answer
 * has, also where Spring Security's never ran (its firewall's refusals). HEAD
 * answers get the status alone. The headers an unfinished answer set for its
 * file are cleared first, so an error never goes out under a file's length,
 * range or ETag.
 */
class ErrorWriter(private val json: JsonMapper) {
    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        status: Int,
        code: ErrorCode,
        message: String,
        headers: Map<String, String> = emptyMap(),
    ) = write(response, status, code, message, withBody = request.method != "HEAD", headers)

    fun write(
        response: HttpServletResponse,
        status: Int,
        code: ErrorCode,
        message: String,
        withBody: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ) {
        if (response.isCommitted) {
            return
        }
        response.resetBuffer()
        response.status = status
        response.setContentLengthLong(-1)
        for (name in FILE_HEADERS) {
            response.setHeader(name, null)
        }
        AnswerHeaders.ALL.forEach(response::setHeader)
        headers.forEach(response::setHeader)
        if (!withBody) {
            return
        }
        response.contentType = "application/json"
        response.characterEncoding = "UTF-8"
        response.outputStream.write(json.writeValueAsBytes(ApiError(code, message)))
    }

    /** No route serves this method and path: a code no operation answers, so a caller can tell it from a missing upload or blob. */
    fun noRoute(request: HttpServletRequest, response: HttpServletResponse) =
        write(request, response, 404, ErrorCode.NO_ROUTE, "Not found.")

    private companion object {
        val FILE_HEADERS = listOf("Content-Disposition", "Content-Range", "Accept-Ranges", "ETag")
    }
}
