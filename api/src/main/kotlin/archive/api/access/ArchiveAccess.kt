package archive.api.access

import archive.api.contract.Account
import archive.api.contract.Folders
import archive.api.contract.Role
import archive.api.contract.Visibility

/**
 * The rules (docs/architecture.md, Accounts and access). Public folders are
 * open to every admitted account; a private folder only to its owner,
 * whatever the role, so private folders can come later without new rules. A
 * shared folder is its owner's alone too until share lists exist.
 */
object ArchiveAccess : AccessPolicy {
    private val ARCHIVE_ROLES = setOf(Role.OWNER, Role.PREMIUM)

    /** Owner and premium accounts. SYSTEM_SUB owns the public root, so no account may carry it. */
    override fun admits(account: Account) = account.role in ARCHIVE_ROLES && account.sub != Folders.SYSTEM_SUB

    override fun can(account: Account, request: AccessRequest): AccessDecision {
        if (!admits(account)) {
            return deny(AccessDenial.NOT_ADMITTED)
        }
        return when (request) {
            is AccessRequest.OnFolder -> onFolder(account, request.action, request.folder)
            is AccessRequest.CreateFolder -> createFolder(account, request.parent, request.visibility)
            is AccessRequest.OnAsset -> onAsset(account, request.action, request.asset, request.folder)
        }
    }

    /** Upload follows the same rule: a public folder, or your own private or shared one. */
    private fun isVisible(account: Account, folder: FolderRef) = when (folder.visibility) {
        Visibility.PUBLIC -> true
        Visibility.PRIVATE, Visibility.SHARED -> folder.ownerSub == account.sub
    }

    private fun mayManage(account: Account, creatorSub: String) = creatorSub == account.sub || account.role == Role.OWNER

    private fun onFolder(account: Account, action: FolderAction, folder: FolderRef): AccessDecision {
        if (!isVisible(account, folder)) {
            return deny(AccessDenial.NOT_VISIBLE)
        }
        return when (action) {
            FolderAction.LIST, FolderAction.UPLOAD -> AccessDecision.Allowed
            FolderAction.RENAME_FOLDER, FolderAction.MOVE_FOLDER, FolderAction.DELETE_FOLDER -> when {
                folder.parentId == null -> deny(AccessDenial.ROOT_FOLDER)
                mayManage(account, folder.ownerSub) -> AccessDecision.Allowed
                else -> deny(AccessDenial.NOT_PERMITTED)
            }
        }
    }

    /** Roots have no parent, so this never makes one; private and shared roots come with their own work. */
    private fun createFolder(account: Account, parent: FolderRef, visibility: Visibility): AccessDecision = when {
        !isVisible(account, parent) -> deny(AccessDenial.NOT_VISIBLE)
        visibility == Visibility.PRIVATE -> deny(AccessDenial.PRIVATE_FOLDERS_NOT_SUPPORTED)
        visibility == Visibility.SHARED -> deny(AccessDenial.SHARED_FOLDERS_NOT_SUPPORTED)
        // A child has its parent's visibility, so one folder's visibility speaks for its whole branch.
        parent.visibility != visibility -> deny(AccessDenial.NOT_PERMITTED)
        else -> AccessDecision.Allowed
    }

    /** folder must be the asset's own folder; any other is refused as not visible. */
    private fun onAsset(account: Account, action: AssetAction, asset: AssetRef, folder: FolderRef): AccessDecision {
        if (asset.folderId != folder.id || !isVisible(account, folder)) {
            return deny(AccessDenial.NOT_VISIBLE)
        }
        return when (action) {
            AssetAction.VIEW, AssetAction.TAG -> AccessDecision.Allowed
            AssetAction.RENAME, AssetAction.MOVE, AssetAction.DELETE ->
                if (mayManage(account, asset.uploaderSub)) AccessDecision.Allowed else deny(AccessDenial.NOT_PERMITTED)
        }
    }

    private fun deny(reason: AccessDenial) = AccessDecision.Denied(reason)
}
