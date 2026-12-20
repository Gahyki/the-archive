package archive.api.assets

import archive.api.access.AccessCheck
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.FolderAction
import archive.api.access.assetNotFound
import archive.api.access.folderNotFound
import archive.api.access.ref
import archive.api.catchup.CatchUp
import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.AssetListResponse
import archive.api.contract.ValidUpdateAsset
import archive.api.contract.ViewGrantResponse
import archive.api.db.PgErrors
import archive.api.db.RowLock
import archive.api.db.inTransaction
import archive.api.folders.FolderRows
import archive.api.grants.GrantIssuer
import archive.api.grants.GrantRequest
import archive.api.storeclient.StoreClient
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

@Service
class AssetService(
    private val assets: AssetRows,
    private val folders: FolderRows,
    private val access: AccessCheck,
    private val catchUp: CatchUp,
    private val grants: GrantIssuer,
    private val store: StoreClient,
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
) {
    fun list(account: Account, folderId: UUID, cursor: CursorPosition?, limit: Int): AssetListResponse {
        val folder = folders.load(folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.LIST, folder.ref()))
        val page = listPage(FolderListing(jdbc, folderId), cursor, limit)
        val items = assets.withPeople(page.items)
        return AssetListResponse(folder, items.map { it.asset }, page.next?.let(Cursor::encode))
    }

    fun get(account: Account, assetId: UUID): Asset {
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.VIEW, asset.ref(), folder.ref()))
        return asset.asset
    }

    /** Every field sent is checked, even one that changes nothing. */
    fun update(account: Account, assetId: UUID, change: ValidUpdateAsset): Asset {
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.VIEW, asset.ref(), folder.ref()))
        if (change.name != null) {
            access.require(account, AccessRequest.OnAsset(AssetAction.RENAME, asset.ref(), folder.ref()))
        }
        if (change.folderId != null) {
            access.require(account, AccessRequest.OnAsset(AssetAction.MOVE, asset.ref(), folder.ref()))
        }
        try {
            return transactions.inTransaction {
                if (change.folderId != null) {
                    // Locked before the asset row: the order a folder delete takes them in.
                    val destination = folders.load(change.folderId, RowLock.FOR_KEY_SHARE) ?: throw folderNotFound()
                    access.require(account, AccessRequest.OnFolder(FolderAction.UPLOAD, destination.ref()))
                }
                val destinationId = change.folderId?.takeIf { it != asset.asset.folderId }
                if (change.name == null && destinationId == null) {
                    return@inTransaction asset
                }
                val updated = jdbc.sql(
                    """
                    update assets set name = coalesce(cast(:name as text), name), folder_id = coalesce(cast(:folderId as uuid), folder_id)
                     where id = :id
                    """,
                )
                    .param("id", assetId)
                    .param("name", change.name)
                    .param("folderId", destinationId)
                    .update()
                if (updated == 0) {
                    throw assetNotFound()
                }
                assets.load(assetId) ?: throw assetNotFound()
            }.asset
        } catch (error: DataAccessException) {
            throw if (PgErrors.isForeignKeyViolation(error)) folderNotFound() else error
        }
    }

    fun delete(account: Account, assetId: UUID) {
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.DELETE, asset.ref(), folder.ref()))
        val blobId = transactions.inTransaction {
            val blobId = jdbc.sql("delete from assets where id = :id returning blob_id")
                .param("id", assetId)
                .query(String::class.java)
                .optional()
                .orElse(null) ?: throw assetNotFound()
            catchUp.queueBlobDeletions(listOf(blobId))
            blobId
        }
        catchUp.run(listOf(CatchUp.Job(CatchUp.Kind.BLOB, blobId, account.sub)), answered = false)
    }

    /**
     * Signs a view grant, then uses it to ask the store for the blob's current
     * state and saves a changed derivative state. Answers with the grant either way.
     */
    fun view(account: Account, assetId: UUID): ViewGrantResponse {
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.VIEW, asset.ref(), folder.ref()))
        val grant = grants.issue(GrantRequest.View(account.sub, asset.id, asset.blobId, asset.asset.name))
        val answer = catchUp.ask { store.blobInfo(asset.blobId, grant.token, VIEW_INFO_TIMEOUT) }
        val info = answer.value
        if (info != null && info.blobId == asset.blobId && info.derivative != asset.asset.derivative) {
            catchUp.bestEffort { assets.setDerivative(asset.id, info.derivative) }
        }
        if (answer.answered) {
            catchUp.run(emptyList(), answered = true)
        }
        return ViewGrantResponse(asset.id, asset.blobId, store.publicUrl, grant.token, grant.expiresAt)
    }

    companion object {
        /** How long a view waits for the store's BlobInfo before answering without it. */
        val VIEW_INFO_TIMEOUT: Duration = Duration.ofSeconds(2)
    }
}
