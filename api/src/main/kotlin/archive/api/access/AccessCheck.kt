package archive.api.access

import archive.api.contract.Account
import archive.api.contract.ErrorCode
import archive.api.contract.Folder
import archive.api.http.ApiException
import org.springframework.stereotype.Component

fun Folder.ref() = FolderRef(id, parentId, visibility, ownerSub)

fun folderNotFound() = ApiException.notFound("That folder doesn't exist.")

fun assetNotFound() = ApiException.notFound("That file doesn't exist.")

/** Asks the AccessPolicy, and turns its no into the answer the spec gives. */
@Component
class AccessCheck(private val policy: AccessPolicy) {
    fun allows(account: Account, request: AccessRequest): Boolean = policy.can(account, request) == AccessDecision.Allowed

    fun require(account: Account, request: AccessRequest) {
        val decision = policy.can(account, request)
        if (decision is AccessDecision.Denied) {
            throw refusal(decision.reason, request)
        }
    }

    /** Every folder of these the account may list. */
    fun listable(account: Account, folders: List<Folder>): List<Folder> =
        folders.filter { allows(account, AccessRequest.OnFolder(FolderAction.LIST, it.ref())) }

    private fun refusal(reason: AccessDenial, request: AccessRequest): ApiException = when (reason) {
        AccessDenial.NOT_VISIBLE -> if (request is AccessRequest.OnAsset) assetNotFound() else folderNotFound()
        AccessDenial.NOT_PERMITTED -> ApiException.forbidden(notPermitted(request))
        AccessDenial.PRIVATE_FOLDERS_NOT_SUPPORTED ->
            ApiException(422, ErrorCode.PRIVATE_FOLDERS_NOT_SUPPORTED, "Private folders aren't supported yet.")
        AccessDenial.SHARED_FOLDERS_NOT_SUPPORTED ->
            ApiException(422, ErrorCode.SHARED_FOLDERS_NOT_SUPPORTED, "Shared folders aren't supported yet.")
        AccessDenial.ROOT_FOLDER -> ApiException.forbidden("The top folder can't be renamed, moved or deleted.")
        AccessDenial.NOT_ADMITTED -> ApiException.forbidden("Archive is for owner and premium accounts.")
    }

    private fun notPermitted(request: AccessRequest): String = when (request) {
        is AccessRequest.CreateFolder -> "You can't make a folder here."
        is AccessRequest.OnFolder -> when (request.action) {
            FolderAction.LIST -> "You can't open this folder."
            FolderAction.UPLOAD -> "You can't add files to this folder."
            FolderAction.RENAME_FOLDER -> "Only the folder's creator or the owner can rename it."
            FolderAction.MOVE_FOLDER -> "Only the folder's creator or the owner can move it."
            FolderAction.DELETE_FOLDER -> "Only the folder's creator or the owner can delete it."
        }
        is AccessRequest.OnAsset -> when (request.action) {
            AssetAction.VIEW -> "You can't open this file."
            AssetAction.TAG -> "You can't tag this file."
            AssetAction.RENAME -> "Only the uploader or the owner can rename this file."
            AssetAction.MOVE -> "Only the uploader or the owner can move this file."
            AssetAction.DELETE -> "Only the uploader or the owner can delete this file."
        }
    }
}
