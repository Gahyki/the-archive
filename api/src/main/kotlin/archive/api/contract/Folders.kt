package archive.api.contract

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.Nulls
import java.time.Instant
import java.util.UUID

enum class Visibility(@get:JsonValue val wire: String) {
    PUBLIC("public"),
    PRIVATE("private"),
    SHARED("shared"),
    ;

    companion object {
        fun fromWire(value: String): Visibility? = entries.firstOrNull { it.wire == value }
    }
}

object Folders {
    /** The seeded root of the public tree (V1__initial.sql). */
    val PUBLIC_ROOT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")

    /** ownerSub of folders no account made, such as the public root. No account may carry it. */
    const val SYSTEM_SUB = "archive:system"
}

data class Folder(
    val id: UUID,
    val parentId: UUID?,
    val name: String,
    val visibility: Visibility,
    val ownerSub: String,
    val createdAt: Instant,
)

data class FolderListResponse(val folders: List<Folder>)

/** As sent. validated() checks it and gives the normalized form. */
data class CreateFolderRequest(val parentId: String, val name: String, val visibility: Visibility = Visibility.PUBLIC) {
    fun validated(): ValidCreateFolder =
        ValidCreateFolder(Uuids.parse(parentId, "parentId"), DisplayNames.normalize(name), visibility)
}

data class ValidCreateFolder(val parentId: UUID, val name: String, val visibility: Visibility)

/** Each field may be left out, never sent as null (the spec's strings refuse it). */
data class UpdateFolderRequest(
    @param:JsonSetter(nulls = Nulls.FAIL) val name: String? = null,
    @param:JsonSetter(nulls = Nulls.FAIL) val parentId: String? = null,
) {
    fun validated(): ValidUpdateFolder {
        if (name == null && parentId == null) {
            throw InvalidInput("body", "Send a new name or a new parent.")
        }
        return ValidUpdateFolder(name?.let { DisplayNames.normalize(it) }, parentId?.let { Uuids.parse(it, "parentId") })
    }
}

data class ValidUpdateFolder(val name: String?, val parentId: UUID?)
