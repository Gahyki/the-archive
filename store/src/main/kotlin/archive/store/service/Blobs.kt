package archive.store.service

import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.BlobInfo
import archive.store.contract.ErrorCode
import archive.store.contract.RenditionName
import archive.store.derivatives.Plans
import archive.store.disk.BlobFile
import archive.store.disk.DisplayType
import archive.store.disk.Durable
import archive.store.disk.PosterPlan
import archive.store.disk.PosterState
import archive.store.disk.ReadResult
import archive.store.disk.Records
import archive.store.disk.StoredBlob
import archive.store.disk.StoredDate
import archive.store.disk.StoredDerivative
import archive.store.disk.StoredRendition
import archive.store.disk.StoredRenditions
import archive.store.disk.UploadFile
import archive.store.http.StoreException
import archive.store.media.CapturedOn
import archive.store.media.Sniffed
import archive.store.media.Sniffer
import archive.store.media.UnsupportedFile
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.temporal.ChronoUnit

/** One rendition to serve: where it is, what it is, and its ETag. */
data class RenditionFile(val path: Path, val mime: String, val size: Long, val etag: String)

/** Blobs: filing a finished upload, reading their info and renditions, deleting them, and the count at start. */
class Blobs(
    private val files: BlobFiles,
    private val room: Room,
    private val disk: DiskCheck,
    private val derivatives: Derivatives,
    private val blobLock: KeyedLock,
) {
    private val log = LoggerFactory.getLogger(Blobs::class.java)
    private val paths = files.paths
    private val syncs = files.syncs

    /** A new blob's info.json: its type, date, and which copies to make. */
    fun describe(file: Path, sniffed: Sniffed, blobId: String, size: Long, uploadId: String?, createdAt: Instant): StoredBlob {
        val photo = if (sniffed.kind == AssetKind.IMAGE) CapturedOn.readPhoto(file, sniffed.mime) else null
        val date = photo?.capturedOn ?: sniffed.movie?.let(CapturedOn::ofMovie)
        val plan = Plans.plan(sniffed)
        val ready = derivatives.ready
        return StoredBlob(
            format = 1,
            blobId = blobId,
            kind = sniffed.kind.wire,
            mime = sniffed.mime.wire,
            size = size,
            capturedOn = date?.let { StoredDate(it.year, it.month, it.day) },
            derivative = when {
                plan.display.type == DisplayType.NONE -> StoredDerivative.NOT_NEEDED
                ready -> StoredDerivative.PENDING
                else -> StoredDerivative.NO_TRANSCODER
            },
            renditions = StoredRenditions(StoredRendition(sniffed.mime.wire, size)),
            uploadId = uploadId,
            createdAt = createdAt.truncatedTo(ChronoUnit.MILLIS).toString(),
            plan = plan,
            poster = if (plan.poster != PosterPlan.NONE && ready) PosterState.PENDING else PosterState.NONE,
            orientation = photo?.orientation,
            durationSeconds = sniffed.movie?.durationSeconds,
        )
    }

    /**
     * Moves a completing upload's bytes into blobs/ and writes its info.json.
     * Idempotent. Every file is flushed before its rename and every folder
     * after, so once this returns a power cut can't lose the blob.
     */
    fun file(record: UploadFile): StoredBlob {
        val stored = record.blob ?: throw StoreException(500, ErrorCode.INTERNAL, "Something went wrong.")
        val dir = paths.blobDir(stored.blobId)
        Durable.makeDir(dir.parent)
        syncs.dir(paths.blobsDir())
        Durable.makeDir(dir)
        syncs.dir(dir.parent)
        val data = paths.uploadData(record.uploadId)
        if (Files.exists(data)) {
            Files.move(data, paths.blobFile(stored.blobId, BlobFile.ORIGINAL), StandardCopyOption.ATOMIC_MOVE)
        }
        return when (val info = Records.readBlob(paths.blobFile(stored.blobId, BlobFile.INFO))) {
            ReadResult.Missing, ReadResult.Unreadable -> stored.also(files::write)
            is ReadResult.Found -> info.value.also { syncs.dir(dir) }
            ReadResult.Other -> stored.also { syncs.dir(dir) }
        }
    }

    fun info(blobId: String): BlobInfo {
        disk.check()
        return (files.read(blobId) ?: disk.notFound("No such blob.")).toBlobInfo()
    }

    fun rendition(blobId: String, name: RenditionName): RenditionFile {
        disk.check()
        val stored = files.read(blobId) ?: disk.notFound("No such blob.")
        val info = when (name) {
            RenditionName.ORIGINAL -> stored.renditions.original
            RenditionName.DISPLAY -> stored.renditions.display ?: throw StoreException.notFound("There is no playable copy yet.")
            RenditionName.POSTER -> stored.renditions.poster ?: throw StoreException.notFound("There is no poster.")
        }
        val file = BlobFile.RENDITIONS.first { it.fileName == name.wire }
        return RenditionFile(paths.blobFile(blobId, file), info.mime, info.size, "\"$blobId-${name.wire}-${info.size}\"")
    }

    /** Deletes the blob and its copies; returns the upload id info.json named, if any. */
    fun delete(blobId: String): String? {
        disk.check()
        derivatives.cancel(blobId)
        return blobLock.run(blobId) {
            val dir = paths.blobDir(blobId)
            val sizes = files.sizes(blobId)
            if (Durable.sizeOf(paths.blobFile(blobId, BlobFile.INFO)) == null && sizes.values.all { it == null }) {
                disk.notFound("No such blob.")
            }
            val stored = files.read(blobId)
            val trash = paths.trashEntry(Durable.randomName())
            Files.move(dir, trash, StandardCopyOption.ATOMIC_MOVE)
            syncs.dir(dir.parent)
            room.addBlobBytes(-sizes.values.sumOf { it ?: 0L })
            derivatives.cancel(blobId)
            Durable.deleteTree(trash)
            stored?.uploadId
        }
    }

    /** Whether any of the blob's files are there. */
    fun onDisk(blobId: String?): Boolean =
        blobId != null && BlobFile.entries.any { Durable.sizeOf(paths.blobFile(blobId, it)) != null }

    /**
     * At start: counts every blob's bytes, brings each info.json in line with
     * its files, and queues copies still to make. newTranscoder: ffmpeg
     * changed since the last start, so failed copies get new runs.
     */
    fun scan(uploadIdFor: (String) -> String?, newTranscoder: Boolean) {
        for (blobId in files.ids()) {
            try {
                scanBlob(blobId, uploadIdFor, newTranscoder)
            } catch (error: Exception) {
                log.warn("Blob {} could not be checked; left as it is.", blobId, error)
            }
        }
    }

    private fun scanBlob(blobId: String, uploadIdFor: (String) -> String?, newTranscoder: Boolean) {
        val sizes = files.sizes(blobId).toMutableMap()
        val original = sizes[BlobFile.ORIGINAL]
        val read = Records.readBlob(paths.blobFile(blobId, BlobFile.INFO))
        var stored = (read as? ReadResult.Found)?.value
        if (stored == null && read != ReadResult.Other && original != null) {
            stored = rebuildInfo(blobId, original, uploadIdFor(blobId))
        }
        if (stored == null || original == null) {
            room.addBlobBytes(sizes.values.sumOf { it ?: 0L })
            log.warn("Blob {} has no readable info.json or original; left as it is.", blobId)
            return
        }
        // A copy info.json doesn't list, or of another size, can't be trusted to be whole.
        for ((file, listed) in listOf(BlobFile.DISPLAY to stored.renditions.display, BlobFile.POSTER to stored.renditions.poster)) {
            val size = sizes[file]
            if (size != null && size != listed?.size) {
                Files.deleteIfExists(paths.blobFile(blobId, file))
                sizes[file] = null
            }
        }
        room.addBlobBytes(sizes.values.sumOf { it ?: 0L })
        val fixed = reconcile(stored, sizes, newTranscoder)
        if (fixed != stored) {
            files.write(fixed)
        }
        derivatives.queue(fixed)
    }

    /**
     * A missing, empty or cut-off info.json, with the original still there:
     * sniff the original again. The new info.json lists no copies, so the old
     * ones are removed and made again (nothing says they were whole).
     */
    private fun rebuildInfo(blobId: String, size: Long, uploadId: String?): StoredBlob? {
        val original = paths.blobFile(blobId, BlobFile.ORIGINAL)
        val sniffed = try {
            Sniffer.sniffFile(original)
        } catch (_: UnsupportedFile) {
            log.warn("Blob {} has no readable info.json and its original isn't an accepted type.", blobId)
            return null
        }
        val stored = describe(original, sniffed, blobId, size, uploadId, Files.getLastModifiedTime(original).toInstant())
        files.write(stored)
        log.warn("Blob {} had no readable info.json; rebuilt it from the original.", blobId)
        return stored
    }

    /** Copies whose file is gone are made again; failed ones get another try when due. */
    private fun reconcile(stored: StoredBlob, sizes: Map<BlobFile, Long?>, newTranscoder: Boolean): StoredBlob {
        var next = stored
        if (next.renditions.display != null && sizes[BlobFile.DISPLAY] == null) {
            next = next.copy(renditions = next.renditions.copy(display = null), derivative = StoredDerivative.PENDING)
        }
        if (next.renditions.poster != null && sizes[BlobFile.POSTER] == null) {
            next = next.copy(renditions = next.renditions.copy(poster = null), poster = PosterState.NONE)
        }
        return CopyStates.arm(CopyStates.rearm(next, newTranscoder), derivatives.ready)
    }
}

/** The display name's extension fits the type, or the type's own is added. */
object RenditionNames {
    private val EXTENSIONS = mapOf(
        AcceptedMime.PDF to listOf("pdf"),
        AcceptedMime.JPEG to listOf("jpg", "jpeg"),
        AcceptedMime.PNG to listOf("png"),
        AcceptedMime.HEIC to listOf("heic"),
        AcceptedMime.HEIF to listOf("heif", "hif"),
        AcceptedMime.WEBP to listOf("webp"),
        AcceptedMime.MP4 to listOf("mp4", "m4v"),
        AcceptedMime.QUICKTIME to listOf("mov", "qt"),
        AcceptedMime.MP3 to listOf("mp3"),
        AcceptedMime.M4A to listOf("m4a"),
        AcceptedMime.AAC to listOf("aac"),
    )

    /** HEIC and HEIF are named either way; an audio-only MP4 is often .mp4. */
    private val ALSO_FITS = mapOf(
        AcceptedMime.HEIC to listOf("heif", "hif"),
        AcceptedMime.HEIF to listOf("heic"),
        AcceptedMime.M4A to listOf("mp4", "m4b"),
    )

    private val COPY_EXTENSIONS = mapOf(AcceptedMime.JPEG to "jpg", AcceptedMime.MP4 to "mp4", AcceptedMime.M4A to "m4a")

    /**
     * The name a rendition is saved as. The original keeps its name when the
     * extension fits its real type, and gets that type's extension added
     * otherwise, so a download never comes out as "invoice.exe". The display
     * copy gets its own extension, the poster a suffix.
     */
    fun of(filename: String, rendition: RenditionName, mime: String): String {
        val accepted = AcceptedMime.fromWire(mime)
        val dot = filename.lastIndexOf('.')
        if (rendition == RenditionName.ORIGINAL) {
            val extension = if (dot > 0) filename.substring(dot + 1).lowercase() else ""
            val fits = EXTENSIONS[accepted].orEmpty() + ALSO_FITS[accepted].orEmpty()
            return if (extension in fits) filename else "$filename.${fits.firstOrNull() ?: "bin"}"
        }
        val base = if (dot > 0) filename.substring(0, dot) else filename
        val extension = COPY_EXTENSIONS[accepted] ?: "bin"
        return if (rendition == RenditionName.POSTER) "$base-poster.$extension" else "$base.$extension"
    }
}
