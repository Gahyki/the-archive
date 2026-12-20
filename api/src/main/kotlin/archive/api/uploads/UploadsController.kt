package archive.api.uploads

import archive.api.contract.AcceptedMime
import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.CreateUploadRequest
import archive.api.contract.ErrorCode
import archive.api.contract.UploadGrantResponse
import archive.api.contract.Uuids
import archive.api.http.ApiException
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@RestController
class UploadsController(private val uploads: UploadService, private val json: JsonMapper) {
    /** A type Archive doesn't take is 415, before the rest of the body is read as the contract. */
    @PostMapping("/api/uploads")
    fun create(account: Account, @RequestBody body: JsonNode): ResponseEntity<UploadGrantResponse> {
        if (!body.isObject) {
            throw ApiException.invalid("The request body could not be read.")
        }
        val mime = body.path("mime")
        if (mime.isString && AcceptedMime.fromWire(mime.asString()) == null) {
            throw ApiException(415, ErrorCode.UNSUPPORTED_TYPE, UploadService.TYPE_REFUSED)
        }
        val request = try {
            json.treeToValue(body, CreateUploadRequest::class.java)
        } catch (_: JacksonException) {
            throw ApiException.invalid("The request body could not be read.")
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(uploads.create(account, request.validated()))
    }

    @PostMapping("/api/uploads/{uploadId}/grant")
    fun renew(account: Account, @PathVariable uploadId: String): UploadGrantResponse = uploads.renew(account, Uuids.parse(uploadId, "uploadId"))

    @PostMapping("/api/uploads/{uploadId}/complete")
    fun complete(account: Account, @PathVariable uploadId: String): ResponseEntity<Asset> =
        ResponseEntity.status(HttpStatus.CREATED).body(uploads.complete(account, Uuids.parse(uploadId, "uploadId")))

    @DeleteMapping("/api/uploads/{uploadId}")
    fun cancel(account: Account, @PathVariable uploadId: String): ResponseEntity<Void> {
        uploads.cancel(account, Uuids.parse(uploadId, "uploadId"))
        return ResponseEntity.noContent().build()
    }
}
