package archive.api.assets

import archive.api.access.AssetRef
import archive.api.access.assetNotFound
import archive.api.contract.AcceptedMime
import archive.api.contract.Asset
import archive.api.contract.AssetKind
import archive.api.contract.AssetOrder
import archive.api.contract.CapturedOnSource
import archive.api.contract.DerivativeState
import archive.api.contract.Folder
import archive.api.contract.PartialDate
import archive.api.contract.Person
import archive.api.db.RowLock
import archive.api.db.instant
import archive.api.db.intOrNull
import archive.api.db.uuid
import archive.api.db.uuidArray
import archive.api.folders.FolderRows
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.util.UUID

/** An asset as the api holds it: the contract's Asset plus the store's blob id, which no answer carries. */
data class StoredAsset(val asset: Asset, val blobId: String) : AssetOrder.Sortable {
    override val sortId get() = asset.id.toString()
    override val sortName get() = asset.name
    override val sortUploadedAtMillis get() = asset.uploadedAt.toEpochMilli()
    override val sortCapturedOn get() = asset.capturedOn

    val id: UUID get() = asset.id

    fun ref() = AssetRef(asset.id, asset.folderId, asset.uploaderSub)
}

data class AssetInFolder(val asset: StoredAsset, val folder: Folder)

/** The assets table and the people tagged on each asset. */
@Component
class AssetRows(private val jdbc: JdbcClient, private val folders: FolderRows) {
    fun load(id: UUID, lock: RowLock = RowLock.NONE): StoredAsset? =
        jdbc.sql("select $COLUMNS from assets a where a.id = :id ${lock.sql}")
            .param("id", id)
            .query(::fromRow)
            .optional()
            .orElse(null)
            ?.let { withPeople(listOf(it)).single() }

    /** The asset and its folder, or 404. */
    fun withFolder(id: UUID): AssetInFolder {
        val asset = load(id) ?: throw assetNotFound()
        val folder = folders.load(asset.asset.folderId) ?: throw assetNotFound()
        return AssetInFolder(asset, folder)
    }

    /** Locked, without people. */
    fun lockInFolders(folderIds: List<UUID>): List<StoredAsset> =
        jdbc.sql("select $COLUMNS from assets a where a.folder_id = any(cast(:ids as uuid[])) for update")
            .param("ids", uuidArray(folderIds))
            .query(::fromRow)
            .list()

    fun withPeople(assets: List<StoredAsset>): List<StoredAsset> {
        if (assets.isEmpty()) {
            return assets
        }
        val byAsset = jdbc.sql(
            """
            select ap.asset_id, p.id, p.name
              from asset_people ap join people p on p.id = ap.person_id
             where ap.asset_id = any(cast(:ids as uuid[]))
             order by p.name_key, p.id
            """,
        )
            .param("ids", uuidArray(assets.map { it.id }))
            .query { rs, _ -> rs.uuid("asset_id") to Person(rs.uuid("id"), rs.getString("name")) }
            .list()
            .groupBy({ it.first }, { it.second })
        return assets.map { it.copy(asset = it.asset.copy(people = byAsset[it.id].orEmpty())) }
    }

    fun setDerivative(id: UUID, derivative: DerivativeState) {
        jdbc.sql("update assets set derivative = :derivative where id = :id")
            .param("id", id)
            .param("derivative", derivative.wire)
            .update()
    }

    companion object {
        const val COLUMNS =
            "a.id, a.folder_id, a.blob_id, a.name, a.kind, a.mime, a.size, a.uploaded_at, a.uploader_sub, a.uploader_email, " +
                "a.captured_year, a.captured_month, a.captured_day, a.captured_on_source, a.derivative"

        /** A row selected with COLUMNS, without its people. */
        fun fromRow(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int): StoredAsset {
            val mime = AcceptedMime.fromWire(rs.getString("mime")) ?: error("assets.mime out of range")
            val asset = Asset(
                id = rs.uuid("id"),
                folderId = rs.uuid("folder_id"),
                name = rs.getString("name"),
                kind = AssetKind.entries.first { it.wire == rs.getString("kind") },
                mime = mime,
                size = rs.getLong("size"),
                uploadedAt = rs.instant("uploaded_at"),
                uploaderSub = rs.getString("uploader_sub"),
                uploaderEmail = rs.getString("uploader_email"),
                capturedOn = PartialDate.fromParts(rs.intOrNull("captured_year"), rs.intOrNull("captured_month"), rs.intOrNull("captured_day")),
                capturedOnSource = rs.getString("captured_on_source")?.let { CapturedOnSource.fromWire(it) },
                people = emptyList(),
                derivative = DerivativeState.fromWire(rs.getString("derivative")) ?: error("assets.derivative out of range"),
            )
            return StoredAsset(asset, rs.getString("blob_id"))
        }
    }
}
