package archive.store.contract

import archive.grant.GrantValues
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue
import java.time.YearMonth

/** ErrorCode in openapi/store.yaml (the same list as the api's). */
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
}

data class ApiErrorDetail(val code: ErrorCode, val message: String)

/** Every error answer. The message is a fixed sentence for people: never a path, an exception message or ffmpeg output. */
data class ApiError(val error: ApiErrorDetail) {
    constructor(code: ErrorCode, message: String) : this(ApiErrorDetail(code, message))
}

/** The whole /health body, always: nothing about the machine, its disk or the store's version. */
data class HealthResponse(val status: String = "ok")

enum class AssetKind(@get:JsonValue val wire: String) {
    IMAGE("image"),
    VIDEO("video"),
    AUDIO("audio"),
    PDF("pdf"),
}

/** Every type the store takes, decided by sniffing the bytes, never the name or the client's type. */
enum class AcceptedMime(@get:JsonValue val wire: String, val kind: AssetKind) {
    PDF("application/pdf", AssetKind.PDF),
    JPEG("image/jpeg", AssetKind.IMAGE),
    PNG("image/png", AssetKind.IMAGE),
    HEIC("image/heic", AssetKind.IMAGE),
    HEIF("image/heif", AssetKind.IMAGE),
    WEBP("image/webp", AssetKind.IMAGE),
    MP4("video/mp4", AssetKind.VIDEO),
    QUICKTIME("video/quicktime", AssetKind.VIDEO),
    MP3("audio/mpeg", AssetKind.AUDIO),
    M4A("audio/mp4", AssetKind.AUDIO),
    AAC("audio/aac", AssetKind.AUDIO),
    ;

    companion object {
        /** MP4, MOV and M4A are one container whose tracks decide video or audio; ADTS AAC is often declared as M4A. */
        private val MP4_FAMILY_DECLARED = setOf(MP4, QUICKTIME, M4A, AAC)
        private val MP4_FAMILY_SNIFFED = setOf(MP4, QUICKTIME, M4A)

        fun fromWire(value: String): AcceptedMime? = entries.firstOrNull { it.wire == value }

        /** Whether the type the bytes turned out to be fits the declared one: the same kind, or in the MP4 family either kind. */
        fun sniffedFitsDeclared(declared: AcceptedMime, sniffed: AcceptedMime): Boolean =
            declared.kind == sniffed.kind || (declared in MP4_FAMILY_DECLARED && sniffed in MP4_FAMILY_SNIFFED)
    }
}

enum class DerivativeState(@get:JsonValue val wire: String) {
    NOT_NEEDED("not-needed"),
    PENDING("pending"),
    READY("ready"),
    FAILED("failed"),
    NO_TRANSCODER("no-transcoder"),
}

/** original: the uploaded bytes. display: the browser-friendly copy. poster: a small JPEG. */
enum class RenditionName(@get:JsonValue val wire: String) {
    ORIGINAL("original"),
    DISPLAY("display"),
    POSTER("poster"),
    ;

    companion object {
        fun fromWire(value: String): RenditionName? = entries.firstOrNull { it.wire == value }
    }
}

/** The local day a photo or clip was taken, as written in the file. Never a time. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PartialDate(val year: Int, val month: Int? = null, val day: Int? = null)

/** PartialDate's rules (openapi/cases/partial-dates.json): a day needs a month and must exist in it. */
object PartialDates {
    fun isValid(date: PartialDate): Boolean {
        val (year, month, day) = date
        return when {
            year !in 1000..9999 -> false
            month == null -> day == null
            month !in 1..12 -> false
            else -> day == null || day in 1..YearMonth.of(year, month).lengthOfMonth()
        }
    }
}

data class RenditionInfo(val mime: String, val size: Long)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Renditions(val original: RenditionInfo, val display: RenditionInfo? = null, val poster: RenditionInfo? = null)

/** What the store knows about one blob. */
data class BlobInfo(
    val blobId: String,
    val kind: AssetKind,
    val mime: AcceptedMime,
    val size: Long,
    val capturedOn: PartialDate?,
    val derivative: DerivativeState,
    val renditions: Renditions,
)

object BlobIds {
    /** Store-generated: 128 random bits as lowercase hex. Never derived from a name or a path. */
    fun isValid(value: String): Boolean = GrantValues.isBlobId(value)
}

object StoreHeaders {
    const val UPLOAD_OFFSET = "Upload-Offset"
    const val UPLOAD_LENGTH = "Upload-Length"
    const val CHUNK_CONTENT_TYPE = "application/offset+octet-stream"

    /** Media elements can't send headers, so renditions also take the grant in the query. */
    const val GRANT_QUERY = "grant"

    /** ?download=1 asks for Content-Disposition: attachment. */
    const val DOWNLOAD_QUERY = "download"

    /** Every answer, user files included: no content runs, nothing frames it. */
    const val CSP = "default-src 'none'; frame-ancestors 'none'; sandbox"
}

object StoreLimits {
    private const val MIB = 1024L * 1024
    private const val GIB = 1024L * MIB

    const val DEFAULT_MAX_FILE_BYTES = 5 * GIB
    const val DEFAULT_QUOTA_BYTES = 250 * GIB

    /** The largest PATCH body the store takes; the web sends 8 MiB. */
    const val MAX_CHUNK_BYTES = 64 * MIB

    /** Partial uploads idle longer than this are removed. */
    const val UPLOAD_RECORD_TTL_SECONDS = 24L * 60 * 60
}
