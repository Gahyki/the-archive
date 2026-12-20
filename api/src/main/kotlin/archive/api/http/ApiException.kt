package archive.api.http

import archive.api.contract.ErrorCode

/** Thrown by route code; ApiErrors turns it into an ApiError answer. The message is shown to people. */
open class ApiException(val status: Int, val code: ErrorCode, message: String) : RuntimeException(message) {
    companion object {
        fun invalid(message: String) = ApiException(400, ErrorCode.INVALID_REQUEST, message)

        fun notFound(message: String = "Not found.") = ApiException(404, ErrorCode.NOT_FOUND, message)

        fun forbidden(message: String) = ApiException(403, ErrorCode.FORBIDDEN, message)

        fun conflict(message: String) = ApiException(409, ErrorCode.CONFLICT, message)
    }
}
