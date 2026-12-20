package archive.store.routes

import archive.grant.UploadGrant
import archive.store.contract.ErrorCode
import archive.store.contract.StoreHeaders
import archive.store.contract.StoreLimits
import archive.store.disk.UploadIds
import archive.store.grants.RouteGrants
import archive.store.http.StoreException
import archive.store.service.Chunk
import archive.store.service.Store
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper

/** A chunk over the limit: refused from its headers; Tomcat closes the connection after any 413, so its body is never read. */
class ChunkTooLarge : StoreException(413, ErrorCode.PAYLOAD_TOO_LARGE, "Chunks can be at most ${StoreLimits.MAX_CHUNK_BYTES} bytes.")

/** The browser sends an upload's bytes in chunks with an upload grant; the api finishes it with a complete grant. */
@RestController
class UploadRoutes(private val store: Store, private val grants: RouteGrants, private val json: JsonMapper) {
    @RequestMapping(method = [RequestMethod.HEAD], path = ["/uploads/{uploadId}"])
    fun status(@PathVariable uploadId: String, request: HttpServletRequest, response: HttpServletResponse) {
        val (offset, length) = store.uploadStatus(uploadGrant(uploadId, request))
        response.setHeader(StoreHeaders.UPLOAD_OFFSET, offset.toString())
        response.setHeader(StoreHeaders.UPLOAD_LENGTH, length.toString())
        response.status = 200
    }

    @PatchMapping("/uploads/{uploadId}")
    fun chunk(@PathVariable uploadId: String, request: HttpServletRequest, response: HttpServletResponse) {
        val claims = uploadGrant(uploadId, request)
        if (request.contentType?.substringBefore(';')?.trim()?.lowercase() != StoreHeaders.CHUNK_CONTENT_TYPE) {
            throw StoreException.invalid("Send chunks as ${StoreHeaders.CHUNK_CONTENT_TYPE}.")
        }
        val offset = byteCount(request.getHeader(StoreHeaders.UPLOAD_OFFSET))
            ?: throw StoreException.invalid("Send ${StoreHeaders.UPLOAD_OFFSET} as a byte count.")
        val length = request.contentLengthLong.takeIf { it >= 0 } ?: throw StoreException.invalid("Send each chunk with a Content-Length.")
        if (length > StoreLimits.MAX_CHUNK_BYTES) {
            throw ChunkTooLarge()
        }
        val next = store.appendChunk(claims, Chunk(offset, length, request.inputStream))
        response.setHeader(StoreHeaders.UPLOAD_OFFSET, next.toString())
        response.status = 204
    }

    @DeleteMapping("/uploads/{uploadId}")
    fun abort(@PathVariable uploadId: String, request: HttpServletRequest, response: HttpServletResponse) {
        store.abortUpload(uploadGrant(uploadId, request))
        response.status = 204
    }

    @PostMapping("/uploads/{uploadId}/complete")
    fun complete(@PathVariable uploadId: String, request: HttpServletRequest, response: HttpServletResponse) {
        val id = idOf(uploadId)
        grants.complete(request, id)
        Json.write(response, json, store.completeUpload(id))
    }

    private fun idOf(value: String) = UploadIds.parse(value) ?: throw StoreException.notFound("No such upload.")

    private fun uploadGrant(uploadId: String, request: HttpServletRequest): UploadGrant = grants.upload(request, idOf(uploadId))

    private fun byteCount(text: String?): Long? = text?.trim()?.takeIf { BYTE_COUNT.matches(it) }?.toLong()

    private companion object {
        val BYTE_COUNT = Regex("^\\d{1,16}$")
    }
}

/** JSON answers, written straight out: no content negotiation, so an odd Accept can't turn one into an error or into its Content-Type. */
object Json {
    fun write(response: HttpServletResponse, json: JsonMapper, value: Any) {
        response.status = 200
        response.contentType = "application/json"
        response.outputStream.write(json.writeValueAsBytes(value))
    }
}
