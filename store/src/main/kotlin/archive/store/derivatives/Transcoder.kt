package archive.store.derivatives

import archive.store.contract.AcceptedMime
import archive.store.disk.DisplayPlan
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** Stops a job: the store stopping, or its blob deleted. Actions registered run once, on cancel. */
class CancelToken {
    @Volatile
    var cancelled = false
        private set
    private val actions = CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        cancelled = true
        actions.forEach(::runQuietly)
    }

    /** Runs action on cancel, at once if already cancelled. */
    fun onCancel(action: () -> Unit) {
        actions += action
        if (cancelled) {
            runQuietly(action)
        }
    }

    private fun runQuietly(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            // Stopping a process that already ended.
        }
    }

    fun throwIfCancelled() {
        if (cancelled) {
            throw CancelledException()
        }
    }
}

class CancelledException : RuntimeException("Cancelled.")

/** No usable ffmpeg: playable copies wait until there is one. */
class TranscoderMissingException : RuntimeException("No ffmpeg: playable copies wait until one is installed.")

data class PosterOptions(
    /** The input's type, so ffmpeg reads it with the matching demuxer instead of guessing. */
    val inputMime: AcceptedMime,
    val seekSeconds: Double?,
    /** EXIF orientation (1-8) to apply to a still image. */
    val orientation: Int?,
)

/** Makes playable copies and posters. The store has one, real or not. */
interface Transcoder {
    /** ffmpeg was found, can decode H.264, HEVC and JPEG, and can encode H.264, AAC and JPEG. */
    val ready: Boolean

    /** Changes when ffmpeg does (another version or build): copies that failed with the old one get new runs. Null without one. */
    val fingerprint: String?

    /** HEIC/HEIF to JPEG (written whole), or a video or audio copy by plan.ffmpeg, which stops soon after it has written maxBytes. */
    fun makeDisplay(input: Path, inputMime: AcceptedMime, output: Path, plan: DisplayPlan, maxBytes: Long, cancel: CancelToken)

    fun makePoster(input: Path, output: Path, options: PosterOptions, cancel: CancelToken)

    object Missing : Transcoder {
        override val ready = false
        override val fingerprint: String? = null

        override fun makeDisplay(input: Path, inputMime: AcceptedMime, output: Path, plan: DisplayPlan, maxBytes: Long, cancel: CancelToken) =
            throw TranscoderMissingException()

        override fun makePoster(input: Path, output: Path, options: PosterOptions, cancel: CancelToken) =
            throw TranscoderMissingException()
    }
}
