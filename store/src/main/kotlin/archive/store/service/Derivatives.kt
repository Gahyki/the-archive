package archive.store.service

import archive.store.contract.AcceptedMime
import archive.store.derivatives.CancelToken
import archive.store.derivatives.JobQueue
import archive.store.derivatives.Plans
import archive.store.derivatives.PosterOptions
import archive.store.derivatives.Transcoder
import archive.store.derivatives.TranscoderMissingException
import archive.store.disk.BlobFile
import archive.store.disk.DisplayType
import archive.store.disk.Durable
import archive.store.disk.OutputFormat
import archive.store.disk.PosterPlan
import archive.store.disk.PosterState
import archive.store.disk.StoredBlob
import archive.store.disk.StoredDerivative
import archive.store.disk.StoredRendition
import archive.store.disk.VideoPlan
import archive.store.media.Heif
import archive.store.media.PictureSize
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Not enough room under the quota or on the disk for a copy; it waits for room. */
class NoRoomException(what: String) : RuntimeException("Not enough room under the quota or on the disk for $what.")

/** A copy reached the room it held; the next try holds next bytes. */
class OutgrewException(what: String, held: Long, val next: Long) :
    RuntimeException("${what.replaceFirstChar(Char::uppercase)} reached the ${Bytes.format(held)} it held.")

/** The JPEG ffmpeg made of a HEIC/HEIF isn't the whole photo. */
class PartialCopyException(message: String) : RuntimeException(message)

/**
 * Makes playable copies and posters, one job at a time. Each holds the room
 * it is expected to take while it is made, and may write no more than that.
 * A playable copy that reaches its hold is made again at once holding twice
 * as much (kept in info.json); a poster that does has failed. A copy that
 * can't be made for lack of room waits and is tried again whenever room is
 * freed and at every start; other failures are tried again at the next
 * starts, three runs in all, and three more whenever ffmpeg changes. The
 * reason stays in info.json, never on the wire.
 */
class Derivatives(
    private val files: BlobFiles,
    private val room: Room,
    private val transcoder: Transcoder,
    private val blobLock: KeyedLock,
) : AutoCloseable {
    private val log = LoggerFactory.getLogger(Derivatives::class.java)
    private val paths = files.paths
    private val queue = JobQueue { key, error -> log.warn("Making the copies of blob {} failed.", key, error) }
    private val roomWaiters = ConcurrentHashMap.newKeySet<String>()

    /** Counts the times room was freed, so a job that found none can tell whether some came back before it started waiting. */
    private val roomFreed = AtomicLong()

    val ready: Boolean get() = transcoder.ready

    /** Jobs queued or running. */
    val queuedJobs: Int get() = queue.pending

    fun idle() = queue.idle()

    /** Copies start once every blob is counted: a hold checked before that would see room the quota doesn't have. */
    fun start() = queue.start()

    fun queue(stored: StoredBlob) {
        if (stored.derivative == StoredDerivative.PENDING || stored.poster == PosterState.PENDING) {
            queue.enqueue(stored.blobId) { cancel -> make(stored.blobId, cancel) }
        }
    }

    /** The blob is being deleted: drop its job, or stop it. */
    fun cancel(blobId: String) {
        queue.cancel(blobId)
        roomWaiters.remove(blobId)
    }

    /** Room was freed. A blob whose own job still runs gets its retry after that job. */
    fun retryRoomWaiters() {
        roomFreed.incrementAndGet()
        roomWaiters.toList().forEach(::queueRetry)
    }

    private fun queueRetry(blobId: String) = queue.enqueue(blobId, again = true) { cancel -> retryForRoom(blobId, cancel) }

    override fun close() = queue.stop()

    private fun retryForRoom(blobId: String, cancel: CancelToken) {
        val armed = blobLock.run(blobId) {
            roomWaiters.remove(blobId)
            val current = files.read(blobId)
            if (current?.waitingForRoom != true) {
                false
            } else {
                files.write(CopyStates.arm(CopyStates.rearm(current), ready))
                true
            }
        }
        if (armed && !cancel.cancelled) {
            make(blobId, cancel)
        }
    }

    private fun make(blobId: String, cancel: CancelToken) {
        var stored = files.read(blobId) ?: return
        val attempt = (stored.attempts ?: 0) + 1
        if (stored.derivative == StoredDerivative.PENDING) {
            makeDisplay(stored, attempt, cancel)
            stored = files.read(blobId) ?: return
        }
        if (stored.poster == PosterState.PENDING && !cancel.cancelled) {
            makePoster(stored, attempt, cancel)
        }
    }

    private fun makeDisplay(stored: StoredBlob, attempt: Int, cancel: CancelToken) {
        val plan = stored.plan.display
        val mime = Plans.displayMime(plan) ?: return
        val heic = plan.type == DisplayType.HEIC_TO_JPEG
        val extension = when {
            heic -> ".jpg"
            plan.ffmpeg?.format == OutputFormat.M4A -> ".m4a"
            else -> ".mp4"
        }
        val original = paths.blobFile(stored.blobId, BlobFile.ORIGINAL)
        val need = maxOf(displayEstimate(stored), stored.copyRoom ?: 0)
        produce(stored.blobId, BlobFile.DISPLAY, extension, need, "a playable copy", cancel, make = { output, hold ->
            transcoder.makeDisplay(original, stored.acceptedMime, output, plan, hold, cancel)
            if (heic) {
                checkWholePhoto(original, output)
            }
        }) { current, result ->
            result.fold(
                onSuccess = { size ->
                    current.copy(
                        derivative = StoredDerivative.READY,
                        renditions = current.renditions.copy(display = StoredRendition(mime.wire, size)),
                        copyRoom = null,
                    )
                },
                onFailure = { error ->
                    when (error) {
                        is TranscoderMissingException -> current.copy(derivative = StoredDerivative.NO_TRANSCODER, failure = CopyStates.reason(error))
                        is OutgrewException -> CopyStates.outgrew(current, error)
                        else -> {
                            val poster = if (current.plan.poster == PosterPlan.DISPLAY_IMAGE) PosterState.FAILED else current.poster
                            CopyStates.failed(current, error, attempt, StoredDerivative.FAILED, poster)
                        }
                    }
                },
            )
        }
    }

    /**
     * Before 8.1, ffmpeg reads a tiled photo (how phones save them) as separate
     * tiles, writes the first one and exits 0, so the JPEG must be the photo's size.
     */
    private fun checkWholePhoto(original: Path, copy: Path) {
        val photo = Heif.photo(original) ?: return
        val made = PictureSize.ofJpeg(copy)
        if (made == null || !photo.isWhole(made)) {
            throw PartialCopyException(
                "The JPEG copy is ${made ?: "unreadable"} but the photo is ${photo.size}: this ffmpeg made one tile of a tiled photo " +
                    "(ffmpeg's changelog adds tiled HEIF to its command line in 8.1).",
            )
        }
    }

    private fun makePoster(stored: StoredBlob, attempt: Int, cancel: CancelToken) {
        val plan = stored.plan.poster
        if (plan == PosterPlan.NONE) {
            return
        }
        val fromDisplay = plan == PosterPlan.DISPLAY_IMAGE
        if (fromDisplay && stored.renditions.display == null) {
            return
        }
        val input = paths.blobFile(stored.blobId, if (fromDisplay) BlobFile.DISPLAY else BlobFile.ORIGINAL)
        val options = PosterOptions(
            inputMime = if (fromDisplay) AcceptedMime.JPEG else stored.acceptedMime,
            seekSeconds = stored.durationSeconds?.let { minOf(1.0, it / 2) },
            orientation = if (fromDisplay) null else stored.orientation,
        )
        produce(stored.blobId, BlobFile.POSTER, ".jpg", POSTER_ESTIMATE_BYTES, "a poster", cancel, make = { output, _ ->
            transcoder.makePoster(input, output, options, cancel)
        }) { current, result ->
            result.fold(
                onSuccess = { size ->
                    current.copy(
                        poster = PosterState.READY,
                        renditions = current.renditions.copy(poster = StoredRendition(AcceptedMime.JPEG.wire, size)),
                    )
                },
                onFailure = { error ->
                    if (error is TranscoderMissingException) {
                        current.copy(poster = PosterState.NONE, failure = CopyStates.reason(error))
                    } else {
                        CopyStates.failed(current, error, attempt, current.derivative, PosterState.FAILED)
                    }
                },
            )
        }
    }

    /**
     * Holds need bytes of room, runs make into a tmp file with the hold as the
     * most it may write, then (under the blob's lock) files it or records why
     * it failed. A file that reached its hold outgrew it. A picture (a HEIC's
     * JPEG, a poster) is one frame, which -fs can't stop part-way, so it is
     * written whole first; the size check throws it away just the same.
     */
    private fun produce(
        blobId: String,
        rendition: BlobFile,
        extension: String,
        need: Long,
        what: String,
        cancel: CancelToken,
        make: (Path, Long) -> Unit,
        update: (StoredBlob, Result<Long>) -> StoredBlob,
    ) {
        val output = paths.tmpFile(Durable.randomName(), extension)
        val freedBefore = roomFreed.get()
        val hold = room.holdForCopy(need)
        try {
            val result = runCatching {
                if (hold == null) {
                    throw NoRoomException(what)
                }
                make(output, hold.bytes)
                val size = Durable.sizeOf(output) ?: 0L
                if (size >= hold.bytes) {
                    throw OutgrewException(what, hold.bytes, 2 * maxOf(hold.bytes, size))
                }
                size.also { files.syncs.file(output) }
            }
            if (cancel.cancelled) {
                return
            }
            when (val error = result.exceptionOrNull()) {
                null, is TranscoderMissingException -> Unit
                is NoRoomException -> log.info("A copy of blob {} waits for room.", blobId)
                is OutgrewException -> log.info("A copy of blob {} outgrew its hold.", blobId)
                else -> log.warn("A copy of blob {} wasn't made.", blobId, error)
            }
            blobLock.run(blobId) {
                val current = files.read(blobId) ?: return@run
                val filed = result.mapCatching { size ->
                    checkNotNull(hold).keep(size)
                    try {
                        Files.move(output, paths.blobFile(blobId, rendition), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (error: IOException) {
                        room.addBlobBytes(-size)
                        throw error
                    }
                    size
                }
                val next = CopyStates.settle(update(current, filed))
                files.write(next)
                if (next.waitingForRoom == true) {
                    roomWaiters.add(blobId)
                    if (roomFreed.get() != freedBefore || next.copyRoom != current.copyRoom) {
                        queueRetry(blobId)
                    }
                }
            }
        } finally {
            hold?.close()
            Files.deleteIfExists(output)
        }
    }

    private companion object {
        const val POSTER_ESTIMATE_BYTES = 1024L * 1024

        /**
         * A re-encode to H.264 can come out bigger than the HEVC it came from; a JPEG of a HEIC photo does;
         * a remux comes out about the original's size, on either side of it.
         */
        fun displayEstimate(stored: StoredBlob): Long = when {
            stored.plan.display.type == DisplayType.HEIC_TO_JPEG -> stored.size * 3
            stored.plan.display.ffmpeg?.video == VideoPlan.H264 -> stored.size * 2
            else -> stored.size + stored.size / 8
        }
    }
}

/** How a blob's copy and poster states move. Pure, so start-up and the queue agree. */
object CopyStates {
    /** Runs a failed copy gets in all (lack of room aside, which is always tried again). */
    const val MAX_ATTEMPTS = 3

    fun reason(error: Throwable): String = (error.message ?: error.javaClass.simpleName).take(2000)

    /** A failed copy or poster: why, and whether it waits for room or counts as a failed run. */
    fun failed(current: StoredBlob, error: Throwable, attempt: Int, derivative: StoredDerivative, poster: PosterState): StoredBlob {
        val next = current.copy(derivative = derivative, poster = poster, failure = reason(error))
        return if (error is NoRoomException) next.copy(waitingForRoom = true) else next.copy(attempts = attempt)
    }

    /** A playable copy reached its hold: not a failed run; it waits for twice the room, and is tried with it at once. */
    fun outgrew(current: StoredBlob, error: OutgrewException): StoredBlob =
        current.copy(derivative = StoredDerivative.FAILED, failure = reason(error), waitingForRoom = true, copyRoom = error.next)

    /** Nothing failed any more: drop the reason and the wait for room. */
    fun settle(stored: StoredBlob): StoredBlob {
        val failed = stored.derivative == StoredDerivative.FAILED || stored.poster == PosterState.FAILED
        return if (failed) stored else stored.copy(failure = null, waitingForRoom = null)
    }

    /**
     * Failed copies due another try: always after lack of room, otherwise
     * until MAX_ATTEMPTS runs failed. A new ffmpeg starts the count again.
     */
    fun rearm(stored: StoredBlob, newTranscoder: Boolean = false): StoredBlob {
        val due = newTranscoder || stored.waitingForRoom == true || (stored.attempts ?: 0) < MAX_ATTEMPTS
        if (!due || (stored.derivative != StoredDerivative.FAILED && stored.poster != PosterState.FAILED)) {
            return stored
        }
        return stored.copy(
            waitingForRoom = null,
            attempts = if (newTranscoder) null else stored.attempts,
            derivative = if (stored.derivative == StoredDerivative.FAILED) StoredDerivative.PENDING else stored.derivative,
            poster = if (stored.poster == PosterState.FAILED) PosterState.NONE else stored.poster,
        )
    }

    /** Copies and posters still to make become pending when there is a transcoder, and wait without one. */
    fun arm(stored: StoredBlob, ready: Boolean): StoredBlob {
        var next = stored
        if (next.plan.display.type != DisplayType.NONE &&
            (next.derivative == StoredDerivative.PENDING || next.derivative == StoredDerivative.NO_TRANSCODER)
        ) {
            next = next.copy(derivative = if (ready) StoredDerivative.PENDING else StoredDerivative.NO_TRANSCODER)
        }
        val posterWanted = next.plan.poster != PosterPlan.NONE && next.renditions.poster == null && next.poster != PosterState.FAILED
        val poster = when {
            posterWanted && ready -> PosterState.PENDING
            posterWanted -> PosterState.NONE
            else -> next.poster
        }
        return next.copy(poster = poster)
    }
}
