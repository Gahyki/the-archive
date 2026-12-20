package archive.store.service

import archive.store.contract.ErrorCode
import archive.store.disk.Marker
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.StorePaths
import archive.store.http.StoreException
import java.time.Duration

class StoreUnavailable(message: String = "The archive's files can't be reached right now.") :
    StoreException(503, ErrorCode.STORE_UNAVAILABLE, message)

/**
 * Whether the data dir is still this store's disk: its marker is there and
 * is the one read at start. An unmounted disk (an empty folder, or none) or
 * another store's disk in its place answers 503 everywhere. A good answer is
 * reused for cacheFor; a 404 always looks again first.
 */
class DiskCheck(private val paths: StorePaths, private val marker: Marker, private val cacheFor: Duration) {
    @Volatile
    private var checkedAt = Long.MIN_VALUE

    fun check(fresh: Boolean = false) {
        val now = System.nanoTime()
        if (!fresh && checkedAt != Long.MIN_VALUE && now - checkedAt < cacheFor.toNanos()) {
            return
        }
        val current = runCatching { Records.readMarker(paths.marker()).valueOrNull() }.getOrNull()
        if (current?.createdAt != marker.createdAt) {
            checkedAt = Long.MIN_VALUE
            throw StoreUnavailable()
        }
        checkedAt = now
    }

    /** A 404 only once the disk is known to be there, so the api never takes a missing disk for a missing blob. */
    fun notFound(message: String): Nothing {
        check(fresh = true)
        throw StoreException.notFound(message)
    }
}
