package archive.store.disk

import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.BlobIds
import archive.store.contract.BlobInfo
import archive.store.contract.DerivativeState
import archive.store.contract.ErrorCode
import archive.store.contract.PartialDate
import archive.store.contract.RenditionInfo
import archive.store.contract.Renditions
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant

// The names written on disk, frozen here so a change to the wire types can't make old records unreadable.
object StoredNames {
    val KINDS = listOf("image", "video", "audio", "pdf")
    val MIMES = listOf(
        "application/pdf", "image/jpeg", "image/png", "image/heic", "image/heif", "image/webp",
        "video/mp4", "video/quicktime", "audio/mpeg", "audio/mp4", "audio/aac",
    )
    val DERIVATIVE_STATES = StoredDerivative.entries.map { it.wire }
}

enum class StoredDerivative(@get:JsonValue val wire: String) {
    NOT_NEEDED("not-needed"),
    PENDING("pending"),
    READY("ready"),
    FAILED("failed"),
    NO_TRANSCODER("no-transcoder"),
}

enum class PosterState(@get:JsonValue val wire: String) { NONE("none"), PENDING("pending"), READY("ready"), FAILED("failed") }

enum class VideoPlan(@get:JsonValue val wire: String) { COPY("copy"), H264("h264"), NONE("none") }

enum class AudioPlan(@get:JsonValue val wire: String) { COPY("copy"), AAC("aac"), NONE("none") }

enum class OutputFormat(@get:JsonValue val wire: String) { MP4("mp4"), M4A("m4a") }

data class FfmpegPlan(val video: VideoPlan, val audio: AudioPlan, val format: OutputFormat)

enum class DisplayType(@get:JsonValue val wire: String) { NONE("none"), HEIC_TO_JPEG("heic-to-jpeg"), FFMPEG("ffmpeg") }

/** How the playable copy is made: not at all, HEIC to JPEG, or ffmpeg with a plan. */
data class DisplayPlan(val type: DisplayType, @get:JsonInclude(JsonInclude.Include.NON_NULL) val ffmpeg: FfmpegPlan? = null) {
    val isValid get() = (type == DisplayType.FFMPEG) == (ffmpeg != null)

    companion object {
        val NONE = DisplayPlan(DisplayType.NONE)
        val HEIC_TO_JPEG = DisplayPlan(DisplayType.HEIC_TO_JPEG)

        fun ffmpeg(plan: FfmpegPlan) = DisplayPlan(DisplayType.FFMPEG, plan)
    }
}

/** video: a frame of the video. image: the original image, scaled. display-image: the display JPEG, scaled. */
enum class PosterPlan(@get:JsonValue val wire: String) { NONE("none"), VIDEO("video"), IMAGE("image"), DISPLAY_IMAGE("display-image") }

data class DerivativePlan(val display: DisplayPlan, val poster: PosterPlan)

data class StoredRendition(val mime: String, val size: Long) {
    val isValid get() = mime in StoredNames.MIMES && size >= 0
}

data class StoredRenditions(
    val original: StoredRendition,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val display: StoredRendition? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val poster: StoredRendition? = null,
)

data class StoredDate(
    val year: Int,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val month: Int? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val day: Int? = null,
)

/**
 * blobs/<shard>/<id>/info.json, format 1 (the same file the TypeScript store
 * wrote). Change its shape only with a new format number.
 */
data class StoredBlob(
    val format: Int,
    val blobId: String,
    val kind: String,
    val mime: String,
    val size: Long,
    val capturedOn: StoredDate?,
    val derivative: StoredDerivative,
    val renditions: StoredRenditions,
    /** null when info.json was rebuilt from the original after its upload record was gone. */
    val uploadId: String?,
    val createdAt: String,
    val plan: DerivativePlan,
    val poster: PosterState,
    val orientation: Int?,
    val durationSeconds: Double?,
    /** Why the last copy or poster failed; kept on disk for the owner, never sent to anyone. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val failure: String? = null,
    /** Runs that ended with a copy or poster failed (lack of room aside); a start retries until there are 3. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val attempts: Int? = null,
    /** The last failure was lack of room: tried again when room is freed, and at every start. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val waitingForRoom: Boolean? = null,
    /** Room the next try of the playable copy holds, since a try reached the room it held. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val copyRoom: Long? = null,
) {
    val acceptedMime: AcceptedMime get() = AcceptedMime.fromWire(mime) ?: error("unchecked mime")

    val isValid: Boolean
        get() = format == 1 && BlobIds.isValid(blobId) && kind in StoredNames.KINDS && mime in StoredNames.MIMES &&
            size >= 0 && renditions.original.isValid && renditions.display?.isValid != false &&
            renditions.poster?.isValid != false && plan.display.isValid && (orientation == null || orientation in 1..8) &&
            (durationSeconds == null || durationSeconds >= 0) && (failure == null || failure.length <= 2000) &&
            (attempts == null || attempts >= 0) && waitingForRoom != false

    fun toBlobInfo(): BlobInfo = BlobInfo(
        blobId = blobId,
        kind = AssetKind.entries.first { it.wire == kind },
        mime = acceptedMime,
        size = size,
        capturedOn = capturedOn?.let { PartialDate(it.year, it.month, it.day) },
        derivative = DerivativeState.entries.first { it.wire == derivative.wire },
        renditions = Renditions(
            original = renditions.original.toInfo(),
            display = renditions.display?.toInfo(),
            poster = renditions.poster?.toInfo(),
        ),
    )

    private fun StoredRendition.toInfo() = RenditionInfo(mime, size)
}

enum class UploadState(@get:JsonValue val wire: String) {
    RECEIVING("receiving"),
    REFUSED("refused"),
    COMPLETING("completing"),
    COMPLETED("completed"),
}

data class Refusal(val status: Int, val code: String, val message: String)

/** uploads/<id>/upload.json. The bytes so far are uploads/<id>/data; its size is the offset. */
data class UploadFile(
    val format: Int,
    val uploadId: String,
    val folderId: String,
    val sub: String,
    val size: Long,
    val mime: String,
    val state: UploadState,
    /** The first bytes were sniffed and looked like an accepted type. */
    val startChecked: Boolean,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val blobId: String? = null,
    /** Written before the move into blobs/, so a restart can finish it. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val blob: StoredBlob? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val refusal: Refusal? = null,
    val createdAt: String,
    val updatedAt: String,
) {
    val acceptedMime: AcceptedMime get() = AcceptedMime.fromWire(mime) ?: error("unchecked mime")

    val isValid: Boolean
        get() = format == 1 && UploadIds.parse(uploadId) != null && UploadIds.parse(folderId) != null && sub.isNotEmpty() &&
            size > 0 && AcceptedMime.fromWire(mime) != null && (blobId == null || BlobIds.isValid(blobId)) &&
            blob?.isValid != false && (refusal == null || ErrorCode.entries.any { it.wire == refusal.code }) &&
            isInstant(createdAt) && isInstant(updatedAt)

    private fun isInstant(text: String) = runCatching { Instant.parse(text) }.isSuccess
}

/** {"format":1,"createdAt":...}: createdAt also tells this store's disk from another store's in its place. */
data class Marker(val format: Int, val createdAt: String) {
    val isValid get() = format == 1 && runCatching { Instant.parse(createdAt) }.isSuccess
}

/** transcoder.json: which ffmpeg the last start had (a hash), so a start with another one retries failed copies. */
data class TranscoderSeen(val format: Int, @get:JsonInclude(JsonInclude.Include.NON_NULL) val fingerprint: String? = null) {
    val isValid get() = format == 1 && (fingerprint == null || FINGERPRINT.matches(fingerprint))

    private companion object {
        val FINGERPRINT = Regex("^[0-9a-z-]{1,128}$")
    }
}

/** What reading a record found. */
sealed interface ReadResult<out T> {
    data class Found<T>(val value: T) : ReadResult<T>

    data object Missing : ReadResult<Nothing>

    /** Empty, cut off, or not JSON. */
    data object Unreadable : ReadResult<Nothing>

    /** JSON of another shape or format. */
    data object Other : ReadResult<Nothing>
}

object Records {
    private val json: JsonMapper = JsonMapper.builder()
        .addModule(KotlinModule.Builder().build())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    fun bytes(value: Any): ByteArray = json.writeValueAsBytes(value) + '\n'.code.toByte()

    fun <T : Any> read(file: Path, type: Class<T>, valid: (T) -> Boolean): ReadResult<T> {
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: NoSuchFileException) {
            return ReadResult.Missing
        }
        val tree = try {
            json.readTree(bytes)
        } catch (_: JacksonException) {
            return ReadResult.Unreadable
        }
        if (tree == null || tree.isMissingNode) {
            return ReadResult.Unreadable
        }
        val value = try {
            json.treeToValue(tree, type)
        } catch (_: JacksonException) {
            return ReadResult.Other
        }
        return if (value != null && valid(value)) ReadResult.Found(value) else ReadResult.Other
    }

    fun readBlob(file: Path) = read(file, StoredBlob::class.java) { it.isValid }

    fun readUpload(file: Path) = read(file, UploadFile::class.java) { it.isValid }

    fun readMarker(file: Path) = read(file, Marker::class.java) { it.isValid }

    fun readTranscoderSeen(file: Path) = read(file, TranscoderSeen::class.java) { it.isValid }

    fun <T> ReadResult<T>.valueOrNull(): T? = (this as? ReadResult.Found<T>)?.value
}
