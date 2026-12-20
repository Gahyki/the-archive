package archive.api.access

import archive.api.contract.Account
import archive.api.contract.Visibility
import java.util.UUID

data class FolderRef(val id: UUID, val parentId: UUID?, val visibility: Visibility, val ownerSub: String)

data class AssetRef(val id: UUID, val folderId: UUID, val uploaderSub: String)

/** list: see the folder and its assets. upload: add assets to it (also the destination check of an asset move). */
enum class FolderAction { LIST, UPLOAD, RENAME_FOLDER, MOVE_FOLDER, DELETE_FOLDER }

enum class AssetAction { VIEW, TAG, RENAME, MOVE, DELETE }

/**
 * A move needs MOVE (or MOVE_FOLDER) on the thing moved and UPLOAD (or
 * CreateFolder) on the destination. folder in OnAsset must be the asset's own
 * folder.
 */
sealed interface AccessRequest {
    data class OnFolder(val action: FolderAction, val folder: FolderRef) : AccessRequest

    data class CreateFolder(val parent: FolderRef, val visibility: Visibility) : AccessRequest

    data class OnAsset(val action: AssetAction, val asset: AssetRef, val folder: FolderRef) : AccessRequest
}

/**
 * NOT_ADMITTED: not an Archive account (members). NOT_VISIBLE: answer 404.
 * NOT_PERMITTED: 403. PRIVATE_FOLDERS_NOT_SUPPORTED and
 * SHARED_FOLDERS_NOT_SUPPORTED: 422. ROOT_FOLDER: no root can be renamed,
 * moved or deleted (403).
 */
enum class AccessDenial {
    NOT_ADMITTED,
    NOT_VISIBLE,
    NOT_PERMITTED,
    PRIVATE_FOLDERS_NOT_SUPPORTED,
    SHARED_FOLDERS_NOT_SUPPORTED,
    ROOT_FOLDER,
}

sealed interface AccessDecision {
    data object Allowed : AccessDecision

    data class Denied(val reason: AccessDenial) : AccessDecision
}

/**
 * The one place that decides what an account can see and do with folders and
 * assets. Routes ask it; nothing else decides. An upload in progress is only
 * its uploader's (UploadService.loadOwn), on top of UPLOAD on its folder.
 */
interface AccessPolicy {
    /** Whether the account may use Archive at all. */
    fun admits(account: Account): Boolean

    fun can(account: Account, request: AccessRequest): AccessDecision
}
