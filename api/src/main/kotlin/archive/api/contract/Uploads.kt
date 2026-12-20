package archive.api.contract

import com.fasterxml.jackson.annotation.JsonValue
import java.time.Instant
import java.util.UUID

object UploadLimits {
    private const val MIB = 1024L * 1024
    private const val GIB = 1024L * MIB

    /** The store's default per-file cap, and the api's (ARCHIVE_MAX_FILE_BYTES); keep the two the same. */
    const val DEFAULT_MAX_FILE_BYTES = 5 * GIB

    /** Bytes per PATCH the web sends, small enough for common proxy body limits. */
    const val CHUNK_BYTES = 8 * MIB

    /** How long a pending upload can be resumed before the api and store drop it. */
    const val RECORD_TTL_SECONDS = 24L * 60 * 60

    /** The largest size JavaScript holds exactly; the web sends sizes as numbers. */
    const val MAX_DECLARED_SIZE = 9_007_199_254_740_991L
}

enum class UploadStatus(@get:JsonValue val wire: String) {
    PENDING("pending"),
    COMPLETED("completed"),
    CANCELLED("cancelled"),
}

data class UploadRecord(
    val id: UUID,
    val folderId: UUID,
    val name: String,
    val size: Long,
    val mime: AcceptedMime,
    val status: UploadStatus,
    val createdAt: Instant,
    val expiresAt: Instant,
    val assetId: UUID?,
)

/** mime: declared by the client; the store checks the bytes. */
data class CreateUploadRequest(val folderId: String, val name: String, val size: Long, val mime: AcceptedMime) {
    fun validated(): ValidCreateUpload {
        if (size !in 1..UploadLimits.MAX_DECLARED_SIZE) {
            throw InvalidInput("size", "Send the file's size in bytes.")
        }
        return ValidCreateUpload(Uuids.parse(folderId, "folderId"), DisplayNames.normalize(name), size, mime)
    }
}

data class ValidCreateUpload(val folderId: UUID, val name: String, val size: Long, val mime: AcceptedMime)

/** Returned by create and by renew (a fresh grant to resume the same upload). */
data class UploadGrantResponse(
    val upload: UploadRecord,
    val storeUrl: String,
    val grant: String,
    val grantExpiresAt: Instant,
    val chunkBytes: Long,
)
