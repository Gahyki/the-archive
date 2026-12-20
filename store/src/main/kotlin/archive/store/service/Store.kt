package archive.store.service

import archive.grant.UploadGrant
import archive.store.config.StoreConfig
import archive.store.contract.BlobInfo
import archive.store.contract.RenditionName
import archive.store.derivatives.Transcoder
import archive.store.disk.DataDir
import archive.store.disk.DataDirException
import archive.store.disk.Durable
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.StorePaths
import archive.store.disk.Syncs
import archive.store.disk.TranscoderSeen
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Timings tests shorten. */
data class StoreTuning(
    /** How long a check that the data dir is still this store's disk is reused. */
    val diskCheckCache: Duration = Duration.ofSeconds(2),
    /** How often partial uploads idle past the TTL are dropped. */
    val sweepEvery: Duration = Duration.ofHours(1),
)

/**
 * The store: the routes' one entry point. Opening it checks the data dir,
 * empties tmp/ and trash/, finishes interrupted completes, counts what is
 * there (so used bytes survive restarts) and queues copies still to make.
 */
class Store private constructor(
    val paths: StorePaths,
    private val room: Room,
    private val disk: DiskCheck,
    private val uploads: Uploads,
    private val blobs: Blobs,
    private val derivatives: Derivatives,
    sweepEvery: Duration,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Store::class.java)
    private val sweeper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread.ofPlatform().name("archive-store-sweep").daemon().unstarted(task)
    }

    init {
        sweeper.scheduleWithFixedDelay(
            { runCatching(::sweep).onFailure { log.warn("Sweeping old uploads failed.", it) } },
            sweepEvery.toMillis(),
            sweepEvery.toMillis(),
            TimeUnit.MILLISECONDS,
        )
    }

    /** /health: throws StoreUnavailable when the disk isn't there. */
    fun checkDisk() = disk.check()

    fun uploadStatus(claims: UploadGrant) = uploads.status(claims)

    fun appendChunk(claims: UploadGrant, chunk: Chunk) = uploads.append(claims, chunk)

    fun abortUpload(claims: UploadGrant) = uploads.abort(claims)

    fun completeUpload(uploadId: String): BlobInfo = uploads.complete(uploadId)

    fun blobInfo(blobId: String): BlobInfo = blobs.info(blobId)

    fun rendition(blobId: String, name: RenditionName): RenditionFile = blobs.rendition(blobId, name)

    /** Deletes the blob, and the completed upload record that names it, so a later complete answers 404. */
    fun deleteBlob(blobId: String) {
        val uploadId = blobs.delete(blobId)
        uploads.forgetCompleted(blobId, uploadId)
        derivatives.retryRoomWaiters()
    }

    fun sweep(): Int = uploads.sweep()

    fun usedBytes(): Long = room.usedBytes()

    /** Waits until no copy is queued or being made. */
    fun idle() = derivatives.idle()

    val queuedJobs: Int get() = derivatives.queuedJobs

    override fun close() {
        sweeper.shutdownNow()
        derivatives.close()
    }

    companion object {
        fun open(
            config: StoreConfig,
            transcoder: Transcoder,
            clock: Clock,
            diskSpace: DiskSpace = DiskSpace.FILE_SYSTEM,
            tuning: StoreTuning = StoreTuning(),
            syncs: Syncs = Syncs.Disk,
        ): Store {
            val paths = DataDir.open(config.dataDir, createIfMissing = config.mayCreateDataDir)
            val marker = Records.readMarker(paths.marker()).valueOrNull()
                ?: throw DataDirException("${paths.root} has no readable ${DataDir.MARKER_FILE} file.")
            val files = BlobFiles(paths, syncs)
            val room = Room(config, paths.root, diskSpace, clock)
            val disk = DiskCheck(paths, marker, tuning.diskCheckCache)
            val blobLock = KeyedLock()
            val derivatives = Derivatives(files, room, transcoder, blobLock)
            val blobs = Blobs(files, room, disk, derivatives, blobLock)
            val uploads = Uploads(paths, syncs, room, disk, blobs, derivatives, clock)
            try {
                Durable.list(paths.tmpDir()).forEach(Durable::deleteTree)
                Durable.list(paths.trashDir()).forEach(Durable::deleteTree)
                uploads.recover()
                val seen = Records.readTranscoderSeen(paths.transcoderSeen()).valueOrNull()
                val newTranscoder = seen?.fingerprint != transcoder.fingerprint
                blobs.scan(uploads::uploadIdFor, newTranscoder)
                if (newTranscoder || seen == null) {
                    Durable.writeAtomic(paths, syncs, paths.transcoderSeen(), Records.bytes(TranscoderSeen(1, transcoder.fingerprint)))
                }
                derivatives.start()
            } catch (error: Exception) {
                derivatives.close()
                throw error
            }
            return Store(paths, room, disk, uploads, blobs, derivatives, tuning.sweepEvery)
        }
    }
}
