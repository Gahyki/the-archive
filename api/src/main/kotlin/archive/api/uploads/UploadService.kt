package archive.api.uploads

import archive.api.access.AccessCheck
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.FolderAction
import archive.api.access.folderNotFound
import archive.api.access.ref
import archive.api.assets.AssetRows
import archive.api.assets.StoredAsset
import archive.api.catchup.CatchUp
import archive.api.config.ApiConfig
import archive.api.contract.AcceptedMime
import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.CapturedOnSource
import archive.api.contract.ErrorCode
import archive.api.contract.UploadGrantResponse
import archive.api.contract.UploadLimits
import archive.api.contract.UploadRecord
import archive.api.contract.UploadStatus
import archive.api.contract.ValidCreateUpload
import archive.api.db.PgErrors
import archive.api.db.RowLock
import archive.api.db.forDb
import archive.api.db.inTransaction
import archive.api.db.instant
import archive.api.db.nowMillis
import archive.api.db.uuid
import archive.api.db.uuidOrNull
import archive.api.folders.FolderRows
import archive.api.grants.GrantIssuer
import archive.api.grants.GrantRequest
import archive.api.http.ApiException
import archive.api.storeclient.StoreBlobInfo
import archive.api.storeclient.StoreClient
import archive.api.storeclient.StoreRequestException
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Service
class UploadService(
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    private val folders: FolderRows,
    private val assets: AssetRows,
    private val access: AccessCheck,
    private val catchUp: CatchUp,
    private val grants: GrantIssuer,
    private val store: StoreClient,
    private val config: ApiConfig,
    private val clock: Clock,
) {
    private data class UploadRow(
        val id: UUID,
        val folderId: UUID,
        val uploaderSub: String,
        val uploaderEmail: String,
        val name: String,
        val size: Long,
        val mime: AcceptedMime,
        val status: UploadStatus,
        val assetId: UUID?,
        val createdAt: Instant,
        val expiresAt: Instant,
    ) {
        fun record() = UploadRecord(id, folderId, name, size, mime, status, createdAt, expiresAt, assetId)
    }

    /** What filing the store's blob came to: the asset, or an answer to give; extraBlob is a blob to delete. */
    private sealed interface Filed {
        val extraBlob: String?

        data class AsAsset(val asset: StoredAsset, override val extraBlob: String?) : Filed

        data class Refused(val error: ApiException, override val extraBlob: String) : Filed
    }

    fun create(account: Account, request: ValidCreateUpload): UploadGrantResponse {
        if (request.size > config.maxFileBytes) {
            throw ApiException(413, ErrorCode.PAYLOAD_TOO_LARGE, "Files can be at most ${ByteSizes.format(config.maxFileBytes)}.")
        }
        val folder = folders.load(request.folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.UPLOAD, folder.ref()))
        val now = clock.nowMillis()
        catchUp.dropExpiredUploads(now, account.sub)
        val row = try {
            jdbc.sql(
                """
                insert into uploads (folder_id, uploader_sub, uploader_email, name, declared_size, declared_mime, created_at, expires_at)
                values (:folderId, :sub, :email, :name, :size, :mime, :now, :expiresAt)
                returning $COLUMNS
                """,
            )
                .param("folderId", folder.id)
                .param("sub", account.sub)
                .param("email", account.email)
                .param("name", request.name)
                .param("size", request.size)
                .param("mime", request.mime.wire)
                .param("now", now.forDb())
                .param("expiresAt", expiry(now).forDb())
                .query(::uploadRow)
                .single()
        } catch (error: DataAccessException) {
            throw if (PgErrors.isForeignKeyViolation(error)) folderNotFound() else error
        }
        // The bytes go straight to the store, so this is the api's last chance to free room before they do.
        catchUp.run(emptyList(), answered = false)
        return grantFor(row)
    }

    fun renew(account: Account, uploadId: UUID): UploadGrantResponse {
        val now = clock.nowMillis()
        val upload = loadOwn(account, uploadId)
        requirePending(upload, now)
        val folder = folders.load(upload.folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.UPLOAD, folder.ref()))
        val row = jdbc.sql("update uploads set expires_at = :expiresAt where id = :id and status = 'pending' returning $COLUMNS")
            .param("id", uploadId)
            .param("expiresAt", expiry(now).forDb())
            .query(::uploadRow)
            .optional()
            .orElse(null)
        if (row == null) {
            requirePending(loadOwn(account, uploadId), now)
            throw uploadNotFound()
        }
        return grantFor(row)
    }

    fun complete(account: Account, uploadId: UUID): Asset {
        val upload = loadOwn(account, uploadId)
        if (upload.status == UploadStatus.COMPLETED) {
            return finished(account, upload).asset
        }
        val now = clock.nowMillis()
        requirePending(upload, now)
        val folder = folders.load(upload.folderId) ?: throw folderNotFound()
        access.require(account, AccessRequest.OnFolder(FolderAction.UPLOAD, folder.ref()))
        if (!markCompleteRequested(uploadId, now)) {
            val latest = loadOwn(account, uploadId)
            if (latest.status == UploadStatus.COMPLETED) {
                return finished(account, latest).asset
            }
            requirePending(latest, now)
            throw uploadNotFound()
        }
        val grant = grants.issue(GrantRequest.Complete(account.sub, uploadId))
        val info = try {
            store.completeUpload(uploadId.toString(), grant.token, STORE_COMPLETE_TIMEOUT)
        } catch (error: Exception) {
            if (CatchUp.isStoreRefusal(error)) {
                catchUp.run(emptyList(), answered = true)
            }
            throw storeCompleteRefusal(error)
        }
        val filed = try {
            transactions.inTransaction { file(upload, info) }
        } catch (error: DataAccessException) {
            if (PgErrors.isUniqueViolation(error)) {
                throw ApiException(502, ErrorCode.STORE_UNAVAILABLE, "Your PC named a file Archive already has. Upload it again.")
            }
            throw error
        }
        catchUp.run(listOfNotNull(filed.extraBlob).map { CatchUp.Job(CatchUp.Kind.BLOB, it, account.sub) }, answered = true)
        return when (filed) {
            is Filed.Refused -> throw filed.error
            is Filed.AsAsset -> filed.asset.asset
        }
    }

    /** An upload whose complete was asked for goes to upload_reclaims: the store may hold a blob for it. */
    fun cancel(account: Account, uploadId: UUID) {
        val upload = loadOwn(account, uploadId)
        if (upload.status == UploadStatus.CANCELLED) {
            return
        }
        // Empty when the upload was no longer pending; otherwise whether its complete was asked for.
        val completeAsked = transactions.inTransaction {
            val asked = jdbc.sql(
                "update uploads set status = 'cancelled' where id = :id and status = 'pending' returning (complete_requested_at is not null)",
            )
                .param("id", uploadId)
                .query(Boolean::class.java)
                .optional()
            if (asked.orElse(false)) {
                catchUp.queueUploadReclaims(listOf(uploadId))
            }
            asked
        }
        if (completeAsked.isEmpty) {
            if (loadOwn(account, uploadId).status == UploadStatus.CANCELLED) {
                return
            }
            throw ApiException.conflict("This upload is finished. Delete the file instead.")
        }
        if (completeAsked.get()) {
            catchUp.run(listOf(CatchUp.Job(CatchUp.Kind.UPLOAD, uploadId.toString(), account.sub)), answered = false)
        }
    }

    private fun grantFor(row: UploadRow): UploadGrantResponse {
        val grant = grants.issue(GrantRequest.Upload(row.uploaderSub, row.id, row.folderId, row.size, row.mime))
        return UploadGrantResponse(row.record(), store.publicUrl, grant.token, grant.expiresAt, UploadLimits.CHUNK_BYTES)
    }

    /** Only the account that started an upload can see it. */
    private fun loadOwn(account: Account, uploadId: UUID): UploadRow {
        val row = load(uploadId, RowLock.NONE)
        if (row == null || row.uploaderSub != account.sub) {
            throw uploadNotFound()
        }
        return row
    }

    private fun load(uploadId: UUID, lock: RowLock): UploadRow? =
        jdbc.sql("select $COLUMNS from uploads where id = :id ${lock.sql}")
            .param("id", uploadId)
            .query(::uploadRow)
            .optional()
            .orElse(null)

    private fun requirePending(row: UploadRow, now: Instant) {
        when {
            row.status == UploadStatus.COMPLETED -> throw ApiException.conflict("This upload is already finished.")
            row.status == UploadStatus.CANCELLED -> throw ApiException.conflict("This upload was cancelled.")
            !row.expiresAt.isAfter(now) -> throw ApiException.conflict("This upload expired. Upload the file again.")
        }
    }

    /**
     * Marks a pending upload as one the store may file a blob for, from here on, and keeps its record
     * past the store's answer, so no catch-up drops it while the store finishes. False when it isn't pending.
     */
    private fun markCompleteRequested(uploadId: UUID, now: Instant): Boolean =
        jdbc.sql(
            """
            update uploads set complete_requested_at = coalesce(complete_requested_at, :now), expires_at = greatest(expires_at, :kept)
             where id = :id and status = 'pending' and expires_at > :now
            """,
        )
            .param("id", uploadId)
            .param("now", now.forDb())
            .param("kept", now.plus(STORE_COMPLETE_TIMEOUT).plus(FILING_MARGIN).forDb())
            .update() > 0

    /**
     * Files the store's blob as an asset. Locks the folder, then the upload:
     * the order a folder delete takes them in. Gives the blob to delete instead
     * when the upload can't take it any more.
     */
    private fun file(upload: UploadRow, info: StoreBlobInfo): Filed {
        fun refuse(error: ApiException): Filed {
            catchUp.queueBlobDeletions(listOf(info.blobId))
            return Filed.Refused(error, info.blobId)
        }
        if (folders.load(upload.folderId, RowLock.FOR_KEY_SHARE) == null) {
            return refuse(folderNotFound())
        }
        val current = load(upload.id, RowLock.FOR_UPDATE) ?: return refuse(uploadNotFound())
        when (current.status) {
            UploadStatus.CANCELLED -> return refuse(ApiException.conflict("This upload was cancelled."))
            UploadStatus.COMPLETED -> {
                val existing = current.assetId?.let { assets.load(it) }
                    ?: return refuse(ApiException.conflict("This upload's file was deleted."))
                if (existing.blobId != info.blobId) {
                    catchUp.queueBlobDeletions(listOf(info.blobId))
                    return Filed.AsAsset(existing, info.blobId)
                }
                return Filed.AsAsset(refreshDerivative(existing, info), null)
            }
            UploadStatus.PENDING -> {}
        }
        if (current.size != info.size || !AcceptedMime.sniffedFitsDeclared(current.mime, info.mime) || info.mime.kind != info.kind) {
            jdbc.sql("update uploads set status = 'cancelled' where id = :id").param("id", upload.id).update()
            return refuse(ApiException(502, ErrorCode.STORE_UNAVAILABLE, "Your PC's answer didn't match this upload. Upload it again."))
        }
        val date = info.capturedOn
        val now = clock.nowMillis()
        val asset = jdbc.sql(
            """
            insert into assets as a (folder_id, blob_id, name, kind, mime, size, uploaded_at, uploader_sub, uploader_email,
                                     captured_year, captured_month, captured_day, captured_on_source, derivative)
            values (:folderId, :blobId, :name, :kind, :mime, :size, :now, :sub, :email, :year, :month, :day, :source, :derivative)
            returning ${AssetRows.COLUMNS}
            """,
        )
            .param("folderId", current.folderId)
            .param("blobId", info.blobId)
            .param("name", current.name)
            .param("kind", info.kind.wire)
            .param("mime", info.mime.wire)
            .param("size", info.size)
            .param("now", now.forDb())
            .param("sub", current.uploaderSub)
            .param("email", current.uploaderEmail)
            .param("year", date?.year)
            .param("month", date?.month)
            .param("day", date?.day)
            .param("source", date?.let { CapturedOnSource.FILE.wire })
            .param("derivative", info.derivative.wire)
            .query(AssetRows::fromRow)
            .single()
        jdbc.sql("update uploads set status = 'completed', completed_at = :now, asset_id = :assetId where id = :id")
            .param("id", upload.id)
            .param("now", now.forDb())
            .param("assetId", asset.id)
            .update()
        return Filed.AsAsset(asset, null)
    }

    private fun refreshDerivative(asset: StoredAsset, info: StoreBlobInfo): StoredAsset {
        if (info.blobId != asset.blobId || info.derivative == asset.asset.derivative) {
            return asset
        }
        assets.setDerivative(asset.id, info.derivative)
        return asset.copy(asset = asset.asset.copy(derivative = info.derivative))
    }

    /** A retry after the asset exists: answers with it, refreshing its derivative state if the store answers. */
    private fun finished(account: Account, upload: UploadRow): StoredAsset {
        val assetId = upload.assetId ?: throw ApiException.conflict("This upload's file was deleted.")
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.VIEW, asset.ref(), folder.ref()))
        val answer = catchUp.ask {
            val grant = grants.issue(GrantRequest.Complete(account.sub, upload.id))
            store.completeUpload(upload.id.toString(), grant.token, STORE_QUICK_TIMEOUT)
        }
        val info = answer.value
        var current = asset
        val first = mutableListOf<CatchUp.Job>()
        if (info != null && info.blobId != asset.blobId) {
            catchUp.bestEffort {
                catchUp.queueBlobDeletions(listOf(info.blobId))
                first += CatchUp.Job(CatchUp.Kind.BLOB, info.blobId, account.sub)
            }
        } else if (info != null) {
            catchUp.bestEffort { current = refreshDerivative(asset, info) }
        }
        if (answer.answered) {
            catchUp.run(first, answered = true)
        }
        return current
    }

    private fun storeCompleteRefusal(error: Exception): ApiException {
        if (error is StoreRequestException && error.timedOut) {
            return ApiException(
                503,
                ErrorCode.STORE_UNAVAILABLE,
                "Your PC took too long to check this file. Try again in a minute; the upload is kept.",
            )
        }
        if (error is StoreRequestException && error.status in 200..299) {
            return unusableAnswer()
        }
        if (!CatchUp.isStoreRefusal(error)) {
            return ApiException(503, ErrorCode.STORE_UNAVAILABLE, "Your PC didn't answer. Try again when it's on.")
        }
        val refusal = error as StoreRequestException
        val passed = PASSED_THROUGH[refusal.code]
        return when {
            passed != null -> ApiException(passed.status, refusal.code!!, refusal.message?.takeIf(passed::relays) ?: passed.sentence)
            refusal.code == ErrorCode.NOT_FOUND ->
                ApiException.conflict("Your PC has no bytes for this upload (it may have expired). Upload it again.")
            else -> unusableAnswer()
        }
    }

    private fun unusableAnswer() = ApiException(502, ErrorCode.STORE_UNAVAILABLE, "Your PC's answer couldn't be used. Try again.")

    private fun expiry(now: Instant): Instant = now.plusSeconds(UploadLimits.RECORD_TTL_SECONDS)

    private fun uploadNotFound() = ApiException.notFound("That upload doesn't exist.")

    private fun uploadRow(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = UploadRow(
        id = rs.uuid("id"),
        folderId = rs.uuid("folder_id"),
        uploaderSub = rs.getString("uploader_sub"),
        uploaderEmail = rs.getString("uploader_email"),
        name = rs.getString("name"),
        size = rs.getLong("declared_size"),
        mime = AcceptedMime.fromWire(rs.getString("declared_mime")) ?: error("uploads.declared_mime out of range"),
        status = UploadStatus.entries.first { it.wire == rs.getString("status") },
        assetId = rs.uuidOrNull("asset_id"),
        createdAt = rs.instant("created_at"),
        expiresAt = rs.instant("expires_at"),
    )

    companion object {
        /** The store sniffs the whole file before it answers complete, so big videos take a while. */
        val STORE_COMPLETE_TIMEOUT: Duration = Duration.ofSeconds(30)

        /** Time to file the store's answer once it comes. */
        private val FILING_MARGIN: Duration = Duration.ofMinutes(1)

        /** For calls the answer doesn't depend on, such as a derivative refresh. */
        val STORE_QUICK_TIMEOUT: Duration = Duration.ofSeconds(3)

        private const val COLUMNS =
            "id, folder_id, uploader_sub, uploader_email, name, declared_size, declared_mime, status, asset_id, created_at, expires_at"

        /** A type Archive doesn't take, said as the web and the store say it; the page already lists the types. */
        const val TYPE_REFUSED = "This type of file isn't accepted."

        /** The store's refusals of complete that reach the browser, with the status the spec gives each and the api's own sentence. */
        private val PASSED_THROUGH = mapOf(
            ErrorCode.UNSUPPORTED_TYPE to StoreRefusal(415, TYPE_REFUSED),
            ErrorCode.PAYLOAD_TOO_LARGE to StoreRefusal(413, "This file is over your PC's limit per file."),
            ErrorCode.QUOTA_EXCEEDED to StoreRefusal(507, "Your PC doesn't have room for this file right now.", relaysStore = false),
            ErrorCode.CONFLICT to StoreRefusal(409, "Your PC couldn't finish this upload. Upload it again."),
        )
    }
}

/**
 * A store refusal the browser sees: the store's sentence when it is plain words, otherwise the api's own.
 * Plain words have no / \ : @ or other symbols (so no path, URL or email), no dotted name (a host, a
 * file, a class) and no dotted number (an IP address, a version). No room always gets the api's
 * sentence, since figures there would tell the size of a disk on the PC.
 */
private class StoreRefusal(val status: Int, val sentence: String, private val relaysStore: Boolean = true) {
    fun relays(message: String): Boolean = relaysStore && PLAIN.matches(message) && !DOTTED.containsMatchIn(message)

    private companion object {
        val PLAIN = Regex("[A-Za-z0-9 .,;()'-]+")
        val DOTTED = Regex("\\.[A-Za-z]|[0-9]\\.[0-9]+\\.")
    }
}
