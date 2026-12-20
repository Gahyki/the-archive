package archive.store.routes

import archive.store.contract.BlobIds
import archive.store.contract.ErrorCode
import archive.store.contract.RenditionName
import archive.store.contract.StoreHeaders
import archive.store.grants.RouteGrants
import archive.store.http.StoreException
import archive.store.service.RenditionFile
import archive.store.service.RenditionNames
import archive.store.service.Store
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption

class RangeNotSatisfiable(size: Long) : StoreException(416, ErrorCode.INVALID_REQUEST, "That range is past the end of the file.") {
    override val headers = mapOf("Content-Range" to "bytes */$size")
}

/** A blob's info and renditions (view grant), and its deletion (delete grant, from the api). */
@RestController
class BlobRoutes(private val store: Store, private val grants: RouteGrants, private val json: JsonMapper) {
    @GetMapping("/blobs/{blobId}")
    fun info(@PathVariable blobId: String, request: HttpServletRequest, response: HttpServletResponse) {
        val id = idOf(blobId)
        grants.blobInfo(request, id)
        Json.write(response, json, store.blobInfo(id))
    }

    @DeleteMapping("/blobs/{blobId}")
    fun delete(@PathVariable blobId: String, request: HttpServletRequest, response: HttpServletResponse) {
        val id = idOf(blobId)
        grants.blobDelete(request, id)
        store.deleteBlob(id)
        response.status = 204
    }

    /** The bytes of one rendition, with Range support; the grant may ride in ?grant= for media elements. */
    @GetMapping("/blobs/{blobId}/{rendition}")
    fun rendition(
        @PathVariable blobId: String,
        @PathVariable rendition: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val id = idOf(blobId)
        val name = RenditionName.fromWire(rendition) ?: throw StoreException.notFound("No such rendition.")
        val claims = grants.rendition(request, id)
        val file = store.rendition(id, name)
        val disposition = if (request.getParameter(StoreHeaders.DOWNLOAD_QUERY) == "1") "attachment" else "inline"
        send(request, response, file, ContentDisposition.of(disposition, RenditionNames.of(claims.filename, name, file.mime)))
    }

    private fun idOf(value: String): String = value.takeIf(BlobIds::isValid) ?: throw StoreException.notFound("No such blob.")

    private fun send(request: HttpServletRequest, response: HttpServletResponse, file: RenditionFile, disposition: String) {
        val ifRange = request.getHeader("If-Range")
        val range = if (ifRange == null || ifRange == file.etag) Ranges.parse(request.getHeader("Range"), file.size) else RangeRequest.Whole
        val part = when (range) {
            RangeRequest.Unsatisfiable -> throw RangeNotSatisfiable(file.size)
            RangeRequest.Whole -> ByteRange(0, file.size - 1)
            is RangeRequest.Part -> range.range
        }
        val channel = try {
            FileChannel.open(file.path, StandardOpenOption.READ)
        } catch (_: NoSuchFileException) {
            throw StoreException.notFound("No such blob.")
        }
        channel.use {
            if (channel.size() < file.size) {
                throw StoreException(500, ErrorCode.INTERNAL, "Something went wrong.", IOException("The file is shorter than its record says."))
            }
            response.setHeader("Accept-Ranges", "bytes")
            response.setHeader("ETag", file.etag)
            response.contentType = file.mime
            response.setHeader("Content-Disposition", disposition)
            response.setContentLengthLong(part.length)
            if (range is RangeRequest.Part) {
                response.setHeader("Content-Range", "bytes ${part.start}-${part.end}/${file.size}")
                response.status = 206
            } else {
                response.status = 200
            }
            copy(channel, part, response)
        }
    }

    /** Streams the range out. A browser that stops reading (a video seeking elsewhere) just ends it. */
    private fun copy(channel: FileChannel, range: ByteRange, response: HttpServletResponse) {
        val out = response.outputStream
        val buffer = ByteBuffer.allocate(BUFFER_BYTES)
        var position = range.start
        var left = range.length
        while (left > 0) {
            buffer.clear().limit(minOf(BUFFER_BYTES.toLong(), left).toInt())
            val read = channel.read(buffer, position)
            if (read <= 0) {
                throw IOException("The file ended early.")
            }
            try {
                out.write(buffer.array(), 0, read)
            } catch (_: IOException) {
                return
            }
            position += read
            left -= read
        }
    }

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
    }
}
