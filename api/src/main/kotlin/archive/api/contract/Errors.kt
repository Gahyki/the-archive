package archive.api.contract

import com.fasterxml.jackson.annotation.JsonValue

/** ErrorCode in openapi/api.yaml. */
enum class ErrorCode(@get:JsonValue val wire: String) {
    INVALID_REQUEST("invalid_request"),
    UNAUTHENTICATED("unauthenticated"),
    FORBIDDEN("forbidden"),
    NOT_FOUND("not_found"),
    NO_ROUTE("no_route"),
    CONFLICT("conflict"),
    ORIGIN_REFUSED("origin_refused"),
    PRIVATE_FOLDERS_NOT_SUPPORTED("private_folders_not_supported"),
    SHARED_FOLDERS_NOT_SUPPORTED("shared_folders_not_supported"),
    PAYLOAD_TOO_LARGE("payload_too_large"),
    QUOTA_EXCEEDED("quota_exceeded"),
    UNSUPPORTED_TYPE("unsupported_type"),
    GRANT_REFUSED("grant_refused"),
    STORE_UNAVAILABLE("store_unavailable"),
    DATABASE_UNAVAILABLE("database_unavailable"),
    SIGN_IN_UNAVAILABLE("sign_in_unavailable"),
    NOT_IMPLEMENTED("not_implemented"),
    INTERNAL("internal"),
    ;

    companion object {
        fun fromWire(value: String): ErrorCode? = entries.firstOrNull { it.wire == value }
    }
}

data class ApiErrorDetail(val code: ErrorCode, val message: String)

/** Every error answer. message is for people: never a path, an exception message or anything internal. */
data class ApiError(val error: ApiErrorDetail) {
    constructor(code: ErrorCode, message: String) : this(ApiErrorDetail(code, message))
}

data class HealthResponse(val status: String = "ok")
