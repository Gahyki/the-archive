package archive.store.service

import archive.grant.UploadGrant
import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.BlobInfo
import archive.store.contract.ErrorCode
import archive.store.contract.StoreHeaders
import archive.store.contract.StoreLimits
import archive.store.disk.Durable
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.Refusal
import archive.store.disk.StoredBlob
import archive.store.disk.StorePaths
import archive.store.disk.Syncs
import archive.store.disk.UploadFile
import archive.store.disk.UploadIds
import archive.store.disk.UploadState
import archive.store.http.StoreException
import archive.store.media.Sniffer
import archive.store.media.StartVerdict
import archive.store.media.UnsupportedFile
import org.slf4j.LoggerFactory
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** A chunk at the wrong offset: 409 with the store's real offset in Upload-Offset. */
class OffsetConflict(val offset: Long) : StoreException(409, ErrorCode.CONFLICT, "This upload continues at byte $offset.") {
    override val headers get() = mapOf(StoreHeaders.UPLOAD_OFFSET to offset.toString())
}

/** One chunk: where it starts, how long Content-Length says it is, and its bytes. */
class Chunk(val offset: Long, val length: Long, val body: InputStream)

/**
 * Pending uploads: chunks streamed to uploads/<id>/data, the first bytes
 * sniffed, and complete, which files the bytes as a new blob. One request at
 * a time per upload.
 */
class Uploads(
    private val paths: StorePaths,
    private val syncs: Syncs,
    private val room: Room,
    private val disk: DiskCheck,
    private val blobs: Blobs,
    private val derivatives: Derivatives,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Uploads::class.java)
    private val records = ConcurrentHashMap<String, UploadFile>()
    private val lock = KeyedLock()

    /** The bytes the store has and the declared length; 0 before the first chunk. */
    fun status(claims: UploadGrant): Pair<Long, Long> {
        val id = idOf(claims.uploadId)
        disk.check()
        val record = records[id] ?: return 0L to claims.size
        match(record, claims)
        if (record.state == UploadState.REFUSED) {
            throw StoreException(409, ErrorCode.CONFLICT, record.refusal?.message ?: "This upload can't be resumed.")
        }
        return (room.offset(id) ?: record.size) to record.size
    }

    /** Writes one chunk at its offset, streaming it to disk. Returns the new offset. */
    fun append(claims: UploadGrant, chunk: Chunk): Long {
        val id = idOf(claims.uploadId)
        disk.check()
        return lock.run(id) {
            var record = records[id]?.also { match(it, claims) } ?: run {
                if (chunk.offset != 0L) {
                    throw OffsetConflict(0)
                }
                start(id, claims)
            }
            when (record.state) {
                UploadState.REFUSED -> throw refusalOf(record)
                UploadState.RECEIVING -> Unit
                else -> throw StoreException(409, ErrorCode.CONFLICT, "This upload is already complete.")
            }
            val current = room.offset(id) ?: 0L
            if (chunk.offset != current) {
                throw OffsetConflict(current)
            }
            if (current + chunk.length > record.size) {
                throw StoreException.invalid("This chunk goes past the declared size.")
            }
            room.beginWrite(id, record.size, current)
            val data = paths.uploadData(id)
            val (offset, failure) = try {
                if (chunk.length > 0) write(data, current, chunk.body, chunk.length) else current to null
            } catch (error: Exception) {
                room.endWrite(id, current)
                throw error
            }
            room.endWrite(id, offset)
            if (failure != null && failure.status >= 500) {
                throw failure
            }
            record = record.copy(updatedAt = clock.stamp())
            if (!record.startChecked && offset >= minOf(record.size, Sniffer.START_BYTES.toLong())) {
                record = checkStart(record, data, offset)
            }
            save(record)
            if (failure != null) {
                throw failure
            }
            offset
        }
    }

    fun abort(claims: UploadGrant) {
        val id = idOf(claims.uploadId)
        disk.check()
        lock.run(id) {
            val record = records[id] ?: return@run
            match(record, claims)
            if (record.state == UploadState.COMPLETING || record.state == UploadState.COMPLETED) {
                throw StoreException(409, ErrorCode.CONFLICT, "This upload is already complete.")
            }
            drop(id)
        }
    }

    /** Checks the bytes, files them under a new blob id and returns its BlobInfo. A retry returns the same blob. */
    fun complete(uploadId: String): BlobInfo {
        val id = idOf(uploadId)
        disk.check()
        return lock.run(id) {
            val record = records[id] ?: throw StoreException.notFound("No such upload; it may have expired.")
            when (record.state) {
                UploadState.REFUSED -> throw refusalOf(record)
                UploadState.COMPLETED -> return@run blobs.info(record.blobId ?: throw StoreException(500, ErrorCode.INTERNAL, INTERNAL))
                else -> Unit
            }
            var completing = record
            if (record.state == UploadState.RECEIVING) {
                val offset = room.offset(id) ?: 0L
                if (offset != record.size) {
                    throw StoreException(409, ErrorCode.CONFLICT, "The upload has $offset of ${record.size} bytes.")
                }
                val stored = examine(record)
                completing = record.copy(state = UploadState.COMPLETING, blobId = stored.blobId, blob = stored, updatedAt = clock.stamp())
                save(completing)
            }
            val stored = finish(completing)
            if (room.forget(id)) {
                room.addBlobBytes(stored.size)
            }
            derivatives.queue(stored)
            stored.toBlobInfo()
        }
    }

    /** The blob was deleted: forget the completed upload that named it, so a later complete answers 404. */
    fun forgetCompleted(blobId: String, uploadId: String?) {
        val ids = uploadId?.let(::listOf) ?: records.values.filter { it.blobId == blobId }.map { it.uploadId }
        for (id in ids) {
            lock.run(id) {
                val record = records[id]
                if (record?.state == UploadState.COMPLETED && record.blobId == blobId) {
                    drop(id)
                }
            }
        }
    }

    fun uploadIdFor(blobId: String): String? = records.values.firstOrNull { it.blobId == blobId }?.uploadId

    /** At start: reads every upload record, finishes interrupted completes, and counts uploads still arriving. */
    fun recover() {
        for (dir in Durable.list(paths.uploadsDir())) {
            val name = dir.fileName.toString()
            if (UploadIds.parse(name) != name) {
                log.warn("Leaving an entry in uploads/ that isn't an upload id.")
                continue
            }
            try {
                recoverOne(name)
            } catch (error: Exception) {
                records.remove(name)
                room.forget(name)
                log.warn("Upload {} could not be recovered; left as it is.", name, error)
            }
        }
    }

    /**
     * Drops partial uploads idle past the TTL, and old refused records.
     * Copies waiting for room get another try, since uploads that went idle
     * hold less room now.
     */
    fun sweep(): Int {
        var removed = 0
        for (id in records.keys.toList()) {
            lock.run(id) {
                val record = records[id]
                if (record != null && expired(record)) {
                    drop(id)
                    removed += 1
                }
            }
        }
        derivatives.retryRoomWaiters()
        return removed
    }

    private fun recoverOne(id: String) {
        val record = Records.readUpload(paths.uploadRecord(id)).valueOrNull()
        if (record == null || record.uploadId != id) {
            if (Durable.sizeOf(paths.uploadData(id)) != null) {
                log.warn("Upload {} has bytes but no readable record; left as it is.", id)
                return
            }
            Durable.deleteTree(paths.uploadDir(id))
            return
        }
        records[id] = record
        if (record.state == UploadState.COMPLETING) {
            finish(record)
        }
        val current = records[id] ?: record
        if (expired(current) || (current.state == UploadState.COMPLETED && !blobs.onDisk(current.blobId))) {
            drop(id)
            return
        }
        if (current.state == UploadState.RECEIVING) {
            val size = Durable.sizeOf(paths.uploadData(id))
            if (size == null || size > current.size) {
                drop(id)
                return
            }
            room.restore(id, current.size, size, Instant.parse(current.updatedAt).toEpochMilli())
        }
    }

    private fun idOf(value: String): String = UploadIds.parse(value) ?: throw StoreException.notFound("No such upload.")

    private fun match(record: UploadFile, claims: UploadGrant) {
        if (record.size != claims.size || record.mime != claims.mime || record.folderId != claims.folderId.lowercase()) {
            throw StoreException(409, ErrorCode.CONFLICT, "This grant doesn't match the upload already started.")
        }
    }

    private fun refusalOf(record: UploadFile): StoreException {
        val refusal = record.refusal ?: Refusal(415, ErrorCode.UNSUPPORTED_TYPE.wire, Sniffer.REFUSED)
        val code = ErrorCode.entries.firstOrNull { it.wire == refusal.code } ?: ErrorCode.UNSUPPORTED_TYPE
        return StoreException(refusal.status, code, refusal.message)
    }

    private fun save(record: UploadFile) {
        Durable.writeAtomic(paths, syncs, paths.uploadRecord(record.uploadId), Records.bytes(record))
        records[record.uploadId] = record
    }

    private fun start(id: String, claims: UploadGrant): UploadFile {
        val mime = AcceptedMime.fromWire(claims.mime) ?: throw StoreException(415, ErrorCode.UNSUPPORTED_TYPE, Sniffer.REFUSED)
        room.reserve(id, claims.size)
        val at = clock.stamp()
        val record = UploadFile(
            format = 1, uploadId = id, folderId = claims.folderId.lowercase(), sub = claims.envelope.sub, size = claims.size,
            mime = mime.wire, state = UploadState.RECEIVING, startChecked = false, createdAt = at, updatedAt = at,
        )
        try {
            Durable.createDir(paths.uploadDir(id))
        } catch (_: FileAlreadyExistsException) {
            room.forget(id)
            log.warn("An upload a request names is already there without a readable record; left as it is.")
            throw StoreException(409, ErrorCode.CONFLICT, "This upload can't be resumed; start it again.")
        } catch (error: Exception) {
            room.forget(id)
            throw error
        }
        try {
            Durable.createFile(paths.uploadData(id))
            save(record)
            syncs.dir(paths.uploadsDir())
        } catch (error: Exception) {
            records.remove(id)
            room.forget(id)
            Durable.deleteTree(paths.uploadDir(id))
            throw error
        }
        return record
    }

    private fun drop(id: String) {
        room.forget(id)
        records.remove(id)
        derivatives.retryRoomWaiters()
        Durable.deleteTree(paths.uploadDir(id))
    }

    private fun refuse(record: UploadFile, error: StoreException): Nothing {
        room.forget(record.uploadId)
        Files.deleteIfExists(paths.uploadData(record.uploadId))
        save(
            record.copy(
                state = UploadState.REFUSED,
                refusal = Refusal(error.status, error.code.wire, error.publicMessage),
                updatedAt = clock.stamp(),
            ),
        )
        derivatives.retryRoomWaiters()
        throw error
    }

    /**
     * Writes the chunk at start (dropping any bytes a failed write left past
     * it), so the file always matches the offset. What arrived before the
     * browser stopped, or before a disk fault, counts.
     */
    private fun write(data: Path, start: Long, body: InputStream, length: Long): Pair<Long, StoreException?> {
        var offset = start
        var failure: StoreException? = null
        var diskFailed = false
        try {
            FileChannel.open(data, StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                if (channel.size() > start) {
                    channel.truncate(start)
                }
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = try {
                        body.read(buffer)
                    } catch (error: IOException) {
                        failure = StoreException(408, ErrorCode.INVALID_REQUEST, "The chunk stopped arriving.", error)
                        break
                    }
                    if (read < 0) {
                        break
                    }
                    if (offset - start + read > length) {
                        failure = StoreException.invalid("The chunk is longer than its Content-Length.")
                        break
                    }
                    try {
                        writeAll(channel, buffer, read, offset)
                    } catch (error: IOException) {
                        diskFailed = true
                        failure = diskFault(error)
                        break
                    }
                    offset += read
                }
            }
            if (failure == null && offset - start != length) {
                failure = StoreException.invalid("The chunk ended before its Content-Length.")
            }
            if (!diskFailed) {
                syncs.file(data)
            }
        } catch (error: IOException) {
            failure = diskFault(error)
        }
        return offset to failure
    }

    private fun writeAll(channel: FileChannel, buffer: ByteArray, length: Int, position: Long) {
        val bytes = ByteBuffer.wrap(buffer, 0, length)
        var at = position
        while (bytes.hasRemaining()) {
            val written = channel.write(bytes, at)
            if (written <= 0) {
                throw IOException("No space left on device")
            }
            at += written
        }
    }

    /**
     * A full disk is 507, told by the free bytes left (the system's words for it change with its language),
     * or by glibc's English words; any other fault is the store's (logged, 503), never the browser's.
     */
    private fun diskFault(error: IOException): StoreException {
        val text = error.message.orEmpty()
        if (room.diskFull() || "No space left" in text || "Disk quota exceeded" in text) {
            return StoreException(507, ErrorCode.QUOTA_EXCEEDED, "The archive has no room left right now.")
        }
        log.warn("Writing an upload chunk failed.", error)
        return StoreException(503, ErrorCode.STORE_UNAVAILABLE, "The store couldn't save this chunk; try again later.")
    }

    /** The first look, at up to HEAD_BYTES: the whole file only when that is all of it. */
    private fun checkStart(record: UploadFile, data: Path, offset: Long): UploadFile {
        val head = FileChannel.open(data, StandardOpenOption.READ).use { Durable.readAt(it, 0, minOf(offset, HEAD_BYTES.toLong()).toInt()) }
        val verdict = try {
            Sniffer.sniffStart(head, complete = head.size.toLong() == record.size)
        } catch (error: UnsupportedFile) {
            refuse(record, error)
        }
        if (verdict is StartVerdict.Plain && !AcceptedMime.sniffedFitsDeclared(record.acceptedMime, verdict.mime)) {
            refuse(record, kindMismatch(verdict.mime.kind, record.acceptedMime.kind))
        }
        return record.copy(startChecked = true)
    }

    private fun examine(record: UploadFile): StoredBlob {
        val data = paths.uploadData(record.uploadId)
        val sniffed = try {
            Sniffer.sniffFile(data)
        } catch (error: UnsupportedFile) {
            refuse(record, error)
        }
        if (!AcceptedMime.sniffedFitsDeclared(record.acceptedMime, sniffed.mime)) {
            refuse(record, kindMismatch(sniffed.kind, record.acceptedMime.kind))
        }
        return blobs.describe(data, sniffed, Durable.randomName(), record.size, record.uploadId, Instant.now(clock))
    }

    /** Files the bytes (idempotent) and marks the record completed. */
    private fun finish(record: UploadFile): StoredBlob {
        val stored = blobs.file(record)
        save(record.copy(state = UploadState.COMPLETED, blob = null, updatedAt = clock.stamp()))
        return stored
    }

    /** A completed record stays while its blob does, so complete answers the same blob for as long as there is one. */
    private fun expired(record: UploadFile): Boolean {
        if (record.state == UploadState.COMPLETED || record.state == UploadState.COMPLETING) {
            return false
        }
        return Instant.parse(record.updatedAt).plusSeconds(StoreLimits.UPLOAD_RECORD_TTL_SECONDS).isBefore(Instant.now(clock))
    }

    private fun kindMismatch(sniffed: AssetKind, declared: AssetKind) =
        UnsupportedFile("This file is ${article(sniffed)}, but it was sent as ${article(declared)}.")

    private fun article(kind: AssetKind) = when (kind) {
        AssetKind.IMAGE -> "an image"
        AssetKind.AUDIO -> "audio"
        AssetKind.PDF -> "a PDF"
        AssetKind.VIDEO -> "a video"
    }

    private companion object {
        const val INTERNAL = "Something went wrong."
        const val BUFFER_BYTES = 64 * 1024
        const val HEAD_BYTES = 64 * 1024
    }
}
