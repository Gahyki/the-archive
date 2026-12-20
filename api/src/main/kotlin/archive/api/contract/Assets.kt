package archive.api.contract

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.fasterxml.jackson.annotation.JsonValue
import java.time.Instant
import java.util.UUID

/** file: pre-filled from the file's own metadata. user: set or edited by someone. */
enum class CapturedOnSource(@get:JsonValue val wire: String) {
    FILE("file"),
    USER("user"),
    ;

    companion object {
        fun fromWire(value: String): CapturedOnSource? = entries.firstOrNull { it.wire == value }
    }
}

/** derivative is a hint that can lag; the viewer reads the live state from the store's BlobInfo. */
data class Asset(
    val id: UUID,
    val folderId: UUID,
    val name: String,
    val kind: AssetKind,
    val mime: AcceptedMime,
    val size: Long,
    val uploadedAt: Instant,
    val uploaderSub: String,
    val uploaderEmail: String,
    val capturedOn: PartialDate?,
    val capturedOnSource: CapturedOnSource?,
    val people: List<Person>,
    val derivative: DerivativeState,
)

object AssetPages {
    const val DEFAULT_SIZE = 100
    const val MAX_SIZE = 500
    const val MAX_CURSOR_LENGTH = 2048
}

/** One page of a folder's assets in AssetOrder. nextCursor null on the last page. */
data class AssetListResponse(val folder: Folder, val assets: List<Asset>, val nextCursor: String?)

/** Rename and move; each field may be left out, never sent as null. Tags have their own route because their rights differ. */
data class UpdateAssetRequest(
    @param:JsonSetter(nulls = Nulls.FAIL) val name: String? = null,
    @param:JsonSetter(nulls = Nulls.FAIL) val folderId: String? = null,
) {
    fun validated(): ValidUpdateAsset {
        if (name == null && folderId == null) {
            throw InvalidInput("body", "Send a new name or a new folder.")
        }
        return ValidUpdateAsset(name?.let { DisplayNames.normalize(it) }, folderId?.let { Uuids.parse(it, "folderId") })
    }
}

data class ValidUpdateAsset(val name: String?, val folderId: UUID?)

/** Replaces the asset's tags. people are names; the api finds or creates each person. capturedOn must be sent, even as null. */
data class SetTagsRequest(@param:JsonProperty(required = true) val capturedOn: PartialDate?, val people: List<String>) {
    fun validated(): ValidSetTags {
        if (people.size > PersonNames.MAX_PER_ASSET) {
            throw InvalidInput("people", "Tag at most ${PersonNames.MAX_PER_ASSET} people.")
        }
        val names = people.mapIndexed { index, name -> PersonNames.validated(name, "people.$index") }
        return ValidSetTags(capturedOn?.validated("capturedOn"), names)
    }
}

data class ValidSetTags(val capturedOn: PartialDate?, val people: List<String>)

/** What the browser needs to fetch one asset's bytes from the store. */
data class ViewGrantResponse(
    val assetId: UUID,
    val blobId: String,
    val storeUrl: String,
    val grant: String,
    val expiresAt: Instant,
)
