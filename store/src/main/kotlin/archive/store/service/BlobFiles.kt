package archive.store.service

import archive.store.contract.BlobIds
import archive.store.disk.BlobFile
import archive.store.disk.Durable
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.StoredBlob
import archive.store.disk.StorePaths
import archive.store.disk.Syncs
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

/** Reads and writes blobs' info.json, durably. */
class BlobFiles(val paths: StorePaths, val syncs: Syncs) {
    fun read(blobId: String): StoredBlob? = Records.readBlob(paths.blobFile(blobId, BlobFile.INFO)).valueOrNull()

    fun write(stored: StoredBlob) = Durable.writeAtomic(paths, syncs, paths.blobFile(stored.blobId, BlobFile.INFO), Records.bytes(stored))

    /** Each rendition file's size; null where there is no file. */
    fun sizes(blobId: String): Map<BlobFile, Long?> = BlobFile.RENDITIONS.associateWith { Durable.sizeOf(paths.blobFile(blobId, it)) }

    /** The blob folders on disk: blobs/<first 2 hex>/<blob id>. Anything else there is skipped. */
    fun ids(): List<String> = Durable.list(paths.blobsDir()).filter { SHARD.matches(it.fileName.toString()) }.flatMap { shard ->
        Durable.list(shard).map { it.fileName.toString() }.filter { BlobIds.isValid(it) && it.startsWith(shard.fileName.toString()) }
    }

    private companion object {
        val SHARD = Regex("^[0-9a-f]{2}$")
    }
}

/** Instants as records write them: UTC, to the millisecond. */
fun Clock.stamp(): String = Instant.now(this).truncatedTo(ChronoUnit.MILLIS).toString()
