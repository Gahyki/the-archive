package archive.api.storeclient

import archive.api.contract.AcceptedMime
import archive.api.contract.AssetKind
import archive.api.contract.DerivativeState
import archive.api.contract.ErrorCode
import archive.api.contract.PartialDate
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.TimeoutException

/** The store's BlobInfo (openapi/store.yaml), as the api reads it. */
data class StoreBlobInfo(
    val blobId: String,
    val kind: AssetKind,
    val mime: AcceptedMime,
    val size: Long,
    val capturedOn: PartialDate?,
    val derivative: DerivativeState,
    val renditions: StoreRenditions,
)

data class StoreRenditions(val original: StoreRendition, val display: StoreRendition? = null, val poster: StoreRendition? = null)

data class StoreRendition(val mime: String, val size: Long)

/** status null: no answer at all (refused, timed out, DNS). code: the store's ErrorCode, when it sent one. */
class StoreRequestException(message: String, val status: Int?, val code: ErrorCode?, cause: Throwable? = null) :
    RuntimeException(message, cause) {
    /** The store took the call but didn't answer in time. A connect timeout is a store that isn't there. */
    val timedOut: Boolean
        get() {
            val causes = generateSequence(cause) { it.cause }.take(10).toList()
            return status == null && causes.none { it is HttpConnectTimeoutException } &&
                causes.any { it is TimeoutException || it is HttpTimeoutException }
        }
}

/** The api's calls to the store. Only small JSON passes here; file bytes never do. */
interface StoreClient {
    /** The store's URL as browsers reach it. */
    val publicUrl: String

    fun health(timeout: Duration)

    fun completeUpload(uploadId: String, grant: String, timeout: Duration): StoreBlobInfo

    fun blobInfo(blobId: String, grant: String, timeout: Duration): StoreBlobInfo

    fun deleteBlob(blobId: String, grant: String, timeout: Duration)
}
