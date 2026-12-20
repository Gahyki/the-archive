package archive.api.http

import archive.api.contract.ApiError
import archive.api.contract.ErrorCode
import jakarta.servlet.http.HttpServletResponse
import tools.jackson.databind.json.JsonMapper

/**
 * Writes an ApiError straight to the response, so filters and error handlers answer the same way, with
 * the headers every answer has, also where Spring Security's never ran (its firewall's refusals).
 */
class ErrorWriter(private val json: JsonMapper) {
    fun write(response: HttpServletResponse, status: Int, code: ErrorCode, message: String) {
        if (response.isCommitted) {
            return
        }
        response.resetBuffer()
        response.status = status
        response.contentType = "application/json"
        response.characterEncoding = "UTF-8"
        AnswerHeaders.ALL.forEach(response::setHeader)
        response.outputStream.write(json.writeValueAsBytes(ApiError(code, message)))
    }
}
