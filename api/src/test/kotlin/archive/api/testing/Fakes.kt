package archive.api.testing

import archive.api.contract.AcceptedMime
import archive.api.contract.DerivativeState
import archive.api.contract.ErrorCode
import archive.api.contract.PartialDate
import archive.api.grants.GrantIssuer
import archive.api.grants.GrantRequest
import archive.api.grants.IssuedGrant
import archive.api.storeclient.StoreBlobInfo
import archive.api.storeclient.StoreClient
import archive.api.storeclient.StoreRendition
import archive.api.storeclient.StoreRenditions
import archive.api.storeclient.StoreRequestException
import archive.grant.GrantAction
import java.net.http.HttpConnectTimeoutException
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeoutException

/** Records each request and gives "fake-grant:<act>:<n>" tokens, n counting from 1. */
class FakeGrants(private val clock: Clock) : GrantIssuer {
    val issued: MutableList<GrantRequest> = CopyOnWriteArrayList()

    @Synchronized
    override fun issue(request: GrantRequest): IssuedGrant {
        issued += request
        val action = actionOf(request)
        return IssuedGrant("fake-grant:${action.wire}:${issued.size}", clock.instant().plusSeconds(action.ttlSeconds))
    }

    fun last(): GrantRequest = issued.last()

    /** The request a token was issued for. */
    fun forToken(token: String): GrantRequest? {
        val parts = token.split(':')
        val index = parts.getOrNull(2)?.toIntOrNull() ?: return null
        return issued.getOrNull(index - 1)?.takeIf { parts[0] == "fake-grant" && actionOf(it).wire == parts[1] }
    }

    companion object {
        fun actionOf(request: GrantRequest): GrantAction = when (request) {
            is GrantRequest.Upload -> GrantAction.UPLOAD
            is GrantRequest.Complete -> GrantAction.COMPLETE
            is GrantRequest.View -> GrantAction.VIEW
            is GrantRequest.Delete -> GrantAction.DELETE
        }
    }
}

private val random = SecureRandom()

fun newBlobId(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

fun blobInfo(
    mime: AcceptedMime = AcceptedMime.JPEG,
    size: Long = 1000,
    capturedOn: PartialDate? = null,
    derivative: DerivativeState = DerivativeState.NOT_NEEDED,
    kind: archive.api.contract.AssetKind = mime.kind,
) = StoreBlobInfo(newBlobId(), kind, mime, size, capturedOn, derivative, StoreRenditions(StoreRendition(mime.wire, size)))

fun storeError(status: Int, code: ErrorCode, message: String = "No.") = StoreRequestException(message, status, code)

/** As the store client throws when its timeout fires. */
fun timedOut() = StoreRequestException("The store did not answer.", null, null, TimeoutException())

/** As the store client throws when it can't even connect in time. */
fun connectTimedOut() =
    StoreRequestException("The store did not answer.", null, null, ExecutionException(HttpConnectTimeoutException("HTTP connect timed out")))

/**
 * A store in memory. down: every call fails without an answer, as when the
 * PC is off. tunnelOnly: every call gets the tunnel's own error page (a
 * status, no ApiError body), as when the PC is off behind a tunnel. Like the
 * real store, it refuses a grant that isn't for that action and id.
 */
class FakeStore(private val grants: FakeGrants) : StoreClient {
    override val publicUrl = "http://127.0.0.1:7299"

    @Volatile var down = false

    @Volatile var tunnelOnly = false

    /** How long each call takes. */
    @Volatile var delay: Duration = Duration.ZERO

    /** Runs inside completeUpload before it answers, to stage races. */
    @Volatile var beforeComplete: ((String) -> Unit)? = null

    val calls: MutableList<String> = CopyOnWriteArrayList()

    /** Each call with the timeout it was given. */
    val timeouts: MutableList<Pair<String, Duration>> = CopyOnWriteArrayList()
    val blobs = ConcurrentHashMap<String, StoreBlobInfo>()
    val completions = ConcurrentHashMap<String, StoreBlobInfo>()
    val completeErrors = ConcurrentHashMap<String, StoreRequestException>()
    val deleteErrors = ConcurrentHashMap<String, StoreRequestException>()

    fun reset() {
        down = false
        tunnelOnly = false
        delay = Duration.ZERO
        beforeComplete = null
        completeErrors.clear()
        deleteErrors.clear()
    }

    fun callsTo(prefix: String): List<String> = calls.filter { it.startsWith(prefix) }

    /** The timeouts given to the calls whose names start with prefix, in order. */
    fun timeoutsOf(prefix: String): List<Duration> = timeouts.filter { it.first.startsWith(prefix) }.map { it.second }

    override fun health(timeout: Duration) {
        answer("health", timeout)
    }

    override fun completeUpload(uploadId: String, grant: String, timeout: Duration): StoreBlobInfo {
        answer("complete $uploadId", timeout)
        checkGrant(grant) { it is GrantRequest.Complete && it.uploadId.toString() == uploadId }
        completeErrors[uploadId]?.let { throw it }
        val info = completions[uploadId] ?: throw storeError(404, ErrorCode.NOT_FOUND)
        beforeComplete?.invoke(uploadId)
        return blobs.computeIfAbsent(info.blobId) { info }
    }

    override fun blobInfo(blobId: String, grant: String, timeout: Duration): StoreBlobInfo {
        answer("info $blobId", timeout)
        checkGrant(grant) { it is GrantRequest.View && it.blobId == blobId }
        return blobs[blobId] ?: throw storeError(404, ErrorCode.NOT_FOUND)
    }

    override fun deleteBlob(blobId: String, grant: String, timeout: Duration) {
        answer("delete $blobId", timeout)
        checkGrant(grant) { it is GrantRequest.Delete && it.blobId == blobId }
        deleteErrors[blobId]?.let { throw it }
        blobs.remove(blobId) ?: throw storeError(404, ErrorCode.NOT_FOUND)
    }

    private fun answer(call: String, timeout: Duration) {
        calls += call
        timeouts += call to timeout
        if (!delay.isZero) {
            Thread.sleep(delay)
        }
        if (down) {
            throw StoreRequestException("The store did not answer.", null, null)
        }
        if (tunnelOnly) {
            throw StoreRequestException("The store answered 530.", 530, null)
        }
    }

    private fun checkGrant(token: String, fits: (GrantRequest) -> Boolean) {
        val request = grants.forToken(token)
        if (request == null || !fits(request)) {
            throw storeError(401, ErrorCode.GRANT_REFUSED, "This grant is for something else.")
        }
    }
}
