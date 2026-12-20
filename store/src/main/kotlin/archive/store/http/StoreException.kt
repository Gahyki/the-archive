package archive.store.http

import archive.store.contract.ErrorCode

/**
 * Thrown by store code. publicMessage goes to the caller, so it is always a
 * fixed sentence: never a path, an exception's own message or tool output.
 * Details belong in the store's own log, with the cause.
 */
open class StoreException(val status: Int, val code: ErrorCode, val publicMessage: String, cause: Throwable? = null) :
    RuntimeException(publicMessage, cause) {
    /** Headers the error answer carries, set after the ones an unfinished answer had are cleared. */
    open val headers: Map<String, String> get() = emptyMap()

    companion object {
        fun notFound(what: String = "Not found.") = StoreException(404, ErrorCode.NOT_FOUND, what)

        fun invalid(message: String) = StoreException(400, ErrorCode.INVALID_REQUEST, message)
    }
}
