package archive.store.service

import archive.store.config.StoreConfig
import archive.store.contract.ErrorCode
import archive.store.http.StoreException
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.Locale
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.floor

/** Bytes free on the disk that holds the data dir. */
fun interface DiskSpace {
    fun freeBytes(dir: Path): Long

    companion object {
        val FILE_SYSTEM = DiskSpace { dir -> dir.toFile().usableSpace }
    }
}

/**
 * The store's accounting: bytes in blobs (originals, copies, posters), each
 * upload still arriving, which holds room for its whole declared size, or
 * only what it wrote once it has sent nothing for UPLOAD_IDLE, and each copy
 * being made, which holds what it is expected to take. Checks and the holds
 * that follow them happen under one lock, so two writers can't both take the
 * last room.
 */
class Room(private val config: StoreConfig, private val root: Path, private val disk: DiskSpace, private val clock: Clock) {
    private class Upload(val size: Long, var offset: Long, var activeAt: Long, var writing: Boolean = false)

    private val lock = ReentrantLock()
    private var blobBytes = 0L
    private var copyBytes = 0L
    private val uploads = HashMap<String, Upload>()

    /** Room a copy holds while it is made, and the most it may write (ffmpeg's -fs). */
    inner class CopyHold internal constructor(val bytes: Long) : AutoCloseable {
        private var held = true

        /** Lets the hold go and counts the finished copy, which is smaller than the hold, so it fits. */
        fun keep(size: Long) = lock.withLock {
            release()
            blobBytes += size
        }

        override fun close() = lock.withLock { release() }

        private fun release() {
            if (held) {
                held = false
                copyBytes -= bytes
            }
        }
    }

    fun usedBytes(): Long = lock.withLock { usedBytesLocked() }

    /** Whether the disk is down to the free bytes it always keeps. A data dir that is gone isn't a full disk. */
    fun diskFull(): Boolean = Files.isDirectory(root) && disk.freeBytes(root) < MIN_FREE_DISK_BYTES

    /** Bytes written so far for an upload still arriving; null for any other. */
    fun offset(uploadId: String): Long? = lock.withLock { uploads[uploadId]?.offset }

    /** Checks and takes room for a new upload of size, in one step: 413 over the per-file cap, 507 over the quota or the disk. */
    fun reserve(uploadId: String, size: Long, offset: Long = 0) {
        val free = disk.freeBytes(root)
        lock.withLock {
            assertRoom(size, free, offset)
            uploads[uploadId] = Upload(size, offset, now())
        }
    }

    /** Counts an upload found at start; activeAt is when it last took bytes. */
    fun restore(uploadId: String, size: Long, offset: Long, activeAt: Long) = lock.withLock {
        uploads[uploadId] = Upload(size, offset, activeAt)
    }

    /**
     * An upload is about to take bytes: one that went idle (or isn't counted
     * at all) needs room for the rest of its declared size again first.
     */
    fun beginWrite(uploadId: String, size: Long, offset: Long) {
        val free = disk.freeBytes(root)
        lock.withLock {
            val upload = uploads[uploadId]
            if (upload == null || !holds(upload)) {
                assertRoom(size, free, offset)
            }
            uploads.getOrPut(uploadId) { Upload(size, offset, now()) }.apply {
                activeAt = now()
                writing = true
            }
        }
    }

    fun endWrite(uploadId: String, offset: Long) = lock.withLock {
        uploads[uploadId]?.let {
            it.offset = offset
            it.writing = false
            it.activeAt = now()
        }
    }

    /** Stops counting an upload; true if it was counted. */
    fun forget(uploadId: String): Boolean = lock.withLock { uploads.remove(uploadId) != null }

    fun addBlobBytes(bytes: Long) = lock.withLock { blobBytes += bytes }

    /** Holds bytes for a copy if they fit under the quota and on the disk, past what other writers still have to write; null if not. */
    fun holdForCopy(bytes: Long): CopyHold? {
        val free = disk.freeBytes(root)
        return lock.withLock {
            val room = minOf(config.quotaBytes - usedBytesLocked(), free - stillToWrite() - MIN_FREE_DISK_BYTES)
            if (room < bytes) {
                null
            } else {
                copyBytes += bytes
                CopyHold(bytes)
            }
        }
    }

    private fun now() = clock.millis()

    private fun holds(upload: Upload) = upload.writing || now() - upload.activeAt < UPLOAD_IDLE.toMillis()

    private fun usedBytesLocked() = blobBytes + copyBytes + uploads.values.sumOf { if (holds(it)) it.size else it.offset }

    private fun stillToWrite() = copyBytes + uploads.values.filter(::holds).sumOf { maxOf(0, it.size - it.offset) }

    private fun assertRoom(size: Long, free: Long, written: Long) {
        if (size > config.maxFileBytes) {
            throw StoreException(
                413,
                ErrorCode.PAYLOAD_TOO_LARGE,
                "This file is ${Bytes.format(size)}; the limit is ${Bytes.format(config.maxFileBytes)} per file.",
            )
        }
        val need = size - written
        if (usedBytesLocked() + need > config.quotaBytes || free - stillToWrite() - MIN_FREE_DISK_BYTES < need) {
            val what = if (written > 0) "the rest of this file" else "this file"
            throw StoreException(507, ErrorCode.QUOTA_EXCEEDED, "The archive doesn't have room for $what right now.")
        }
    }

    companion object {
        /** The disk keeps at least this much free, whatever the quota says. */
        const val MIN_FREE_DISK_BYTES = 256L * 1024 * 1024

        /** An upload that sends nothing for this long holds only the bytes it wrote; to carry on it needs room for the rest again. */
        val UPLOAD_IDLE: Duration = Duration.ofMinutes(15)
    }
}

/** 1024-based, labelled like the web shows them: "512 bytes", "1.5 MB", "12 GB". */
object Bytes {
    private val UNITS = listOf("KB", "MB", "GB", "TB")

    fun format(bytes: Long): String {
        if (bytes < 1024) {
            return if (bytes == 1L) "1 byte" else "$bytes bytes"
        }
        fun rounded(amount: Double) = BigDecimal(amount).setScale(if (amount < 10) 1 else 0, RoundingMode.HALF_UP).toDouble()
        var value = bytes / 1024.0
        var unit = 0
        while (rounded(value) >= 1024 && unit < UNITS.size - 1) {
            value /= 1024
            unit += 1
        }
        val shown = rounded(value)
        val text = if (value < 10 && shown != floor(shown)) "%.1f".format(Locale.ROOT, shown) else "%,.0f".format(Locale.ROOT, shown)
        return "$text ${UNITS[unit]}"
    }
}
