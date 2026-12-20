package archive.api.folders

import archive.api.access.AccessCheck
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.AssetRef
import archive.api.access.FolderAction
import archive.api.access.folderNotFound
import archive.api.access.ref
import archive.api.assets.AssetRows
import archive.api.catchup.CatchUp
import archive.api.contract.Account
import archive.api.contract.Folder
import archive.api.contract.ValidCreateFolder
import archive.api.contract.ValidUpdateFolder
import archive.api.db.PgErrors
import archive.api.db.RowLock
import archive.api.db.inTransaction
import archive.api.db.instant
import archive.api.db.instantOrNull
import archive.api.db.nowMillis
import archive.api.db.uuid
import archive.api.db.uuidArray
import archive.api.http.ApiException
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

@Service
class FolderService(
    private val folders: FolderRows,
    private val assets: AssetRows,
    private val access: AccessCheck,
    private val catchUp: CatchUp,
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    private val clock: Clock,
) {
    /** A pending upload into a folder being deleted. */
    private data class PendingUpload(val id: UUID, val folderId: UUID, val uploaderSub: String, val expiresAt: Instant, val completeAsked: Boolean)

    fun list(account: Account): List<Folder> = access.listable(account, folders.all())

    fun create(account: Account, request: ValidCreateFolder): Folder {
        val parent = folders.load(request.parentId) ?: throw folderNotFound()
        access.require(account, AccessRequest.CreateFolder(parent.ref(), request.visibility))
        try {
            return folders.insert(parent.id, request.name, request.visibility, account.sub, clock.nowMillis())
        } catch (error: DataAccessException) {
            throw writeRefusal(error)
        }
    }

    /** Every field sent is checked, even one that changes nothing. */
    fun update(account: Account, folderId: UUID, change: ValidUpdateFolder): Folder {
        val folder = folders.load(folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.LIST, folder.ref()))
        if (change.name != null) {
            access.require(account, AccessRequest.OnFolder(FolderAction.RENAME_FOLDER, folder.ref()))
        }
        if (change.parentId != null) {
            access.require(account, AccessRequest.OnFolder(FolderAction.MOVE_FOLDER, folder.ref()))
            val parent = folders.load(change.parentId) ?: throw folderNotFound()
            access.require(account, AccessRequest.CreateFolder(parent.ref(), folder.visibility))
        }
        val newParentId = change.parentId?.takeIf { it != folder.parentId }
        if (change.name == null && newParentId == null) {
            return folder
        }
        try {
            return transactions.inTransaction {
                if (newParentId != null) {
                    folders.lockTree()
                    if (folders.isSelfOrAncestor(folderId, newParentId)) {
                        throw ApiException.conflict("A folder can't go inside itself or its own subfolders.")
                    }
                }
                folders.update(folderId, change.name, newParentId, clock.nowMillis()) ?: throw folderNotFound()
            }
        } catch (error: DataAccessException) {
            throw writeRefusal(error)
        }
    }

    fun delete(account: Account, folderId: UUID, recursive: Boolean) {
        val folder = folders.load(folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.DELETE_FOLDER, folder.ref()))
        val jobs = try {
            transactions.inTransaction { if (recursive) deleteTree(account, folderId) else deleteEmpty(account, folderId) }
        } catch (error: DataAccessException) {
            throw if (PgErrors.isForeignKeyViolation(error)) changedMeanwhile() else error
        }
        if (jobs.isNotEmpty()) {
            catchUp.run(jobs, answered = false)
        }
    }

    /** Returns the store work it leaves. */
    private fun deleteEmpty(account: Account, folderId: UUID): List<CatchUp.Job> {
        val folder = folders.load(folderId, RowLock.FOR_UPDATE) ?: throw folderNotFound()
        if (folders.hasChildrenOrAssets(folderId)) {
            throw ApiException.conflict("This folder isn't empty. Move or delete what's in it first.")
        }
        val uploads = pendingUploadsIn(listOf(folderId))
        if (someoneElseUploading(uploads) { mayDelete(account, it, folder) }) {
            throw ApiException.conflict("Someone is still uploading a file into this folder. Try again when it's done.")
        }
        val jobs = reclaimDropped(uploads, account.sub)
        folders.delete(listOf(folderId))
        return jobs
    }

    /**
     * Deletes the folder, every folder below it, every file in them and the
     * uploads into them, but only when the account may delete each folder and
     * file, and each file still uploading. Returns the store work it leaves.
     */
    private fun deleteTree(account: Account, folderId: UUID): List<CatchUp.Job> {
        folders.lockTree()
        val ids = folders.tree(folderId)
        if (ids.isEmpty()) {
            throw folderNotFound()
        }
        val tree = folders.lockAll(ids).associateBy { it.id }
        val inside = assets.lockInFolders(ids)
        val mayDelete = { asset: AssetRef -> tree[asset.folderId]?.let { mayDelete(account, asset, it) } ?: false }
        val blocked = tree.values.any {
            it.id != folderId && !access.allows(account, AccessRequest.OnFolder(FolderAction.DELETE_FOLDER, it.ref()))
        } || !inside.all { mayDelete(it.ref()) }
        if (blocked) {
            throw ApiException.forbidden("This folder holds files or folders you can't delete.")
        }
        val uploads = pendingUploadsIn(ids)
        if (someoneElseUploading(uploads, mayDelete)) {
            throw ApiException.forbidden("Someone else is uploading into this folder.")
        }
        val blobIds = inside.map { it.blobId }
        jdbc.sql("delete from assets where id = any(cast(:ids as uuid[]))").param("ids", uuidArray(inside.map { it.id })).update()
        catchUp.queueBlobDeletions(blobIds)
        val reclaims = reclaimDropped(uploads, account.sub)
        folders.delete(ids)
        return blobIds.map { CatchUp.Job(CatchUp.Kind.BLOB, it, account.sub) } + reclaims
    }

    private fun mayDelete(account: Account, asset: AssetRef, folder: Folder): Boolean =
        access.allows(account, AccessRequest.OnAsset(AssetAction.DELETE, asset, folder.ref()))

    /** Pending uploads into these folders, locked so no complete starts on them meanwhile. */
    private fun pendingUploadsIn(folderIds: List<UUID>): List<PendingUpload> =
        jdbc.sql(
            """
            select id, folder_id, uploader_sub, expires_at, complete_requested_at from uploads
             where folder_id = any(cast(:ids as uuid[])) and status = 'pending' order by id for update
            """,
        )
            .param("ids", uuidArray(folderIds))
            .query { rs, _ ->
                PendingUpload(
                    rs.uuid("id"),
                    rs.uuid("folder_id"),
                    rs.getString("uploader_sub"),
                    rs.instant("expires_at"),
                    rs.instantOrNull("complete_requested_at") != null,
                )
            }
            .list()

    /** A live upload counts as the file it will become: only someone who may delete that file may drop it. */
    private fun someoneElseUploading(uploads: List<PendingUpload>, mayDelete: (AssetRef) -> Boolean): Boolean {
        val now = clock.nowMillis()
        return uploads.any { it.expiresAt.isAfter(now) && !mayDelete(AssetRef(it.id, it.folderId, it.uploaderSub)) }
    }

    /** The dropped uploads whose complete was asked for: the store may hold a blob for them. */
    private fun reclaimDropped(uploads: List<PendingUpload>, sub: String): List<CatchUp.Job> {
        val ids = uploads.filter { it.completeAsked }.map { it.id }
        catchUp.queueUploadReclaims(ids)
        return ids.map { CatchUp.Job(CatchUp.Kind.UPLOAD, it.toString(), sub) }
    }

    private fun writeRefusal(error: DataAccessException): RuntimeException = when {
        PgErrors.isUniqueViolation(error) -> ApiException.conflict("There's already a folder with that name here.")
        PgErrors.isForeignKeyViolation(error) -> folderNotFound()
        else -> error
    }

    private fun changedMeanwhile() = ApiException.conflict("Something was added to this folder meanwhile. Try again.")
}
