package archive.store.testing

import archive.store.contract.AcceptedMime
import archive.store.derivatives.CancelToken
import archive.store.derivatives.CancelledException
import archive.store.derivatives.PosterOptions
import archive.store.derivatives.Transcoder
import archive.store.disk.DisplayPlan
import archive.store.media.PictureSize
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Writes fixed bytes instead of running ffmpeg, and records each call.
 * heicJpeg: a HEIC's copy is a JPEG of this size instead of bytes that aren't a picture.
 * displayBytes: a video or audio copy is this many bytes, cut off just past maxBytes as ffmpeg's -fs does.
 * posterBytes: a poster is this many bytes, whole, as a picture is.
 */
class FakeTranscoder(
    @Volatile var fail: Boolean = false,
    override val fingerprint: String = "fake",
    private val heicJpeg: PictureSize? = null,
    private val displayBytes: Int? = null,
    private val posterBytes: Int? = null,
    private val failure: () -> String = { "fake transcoder failed" },
) : Transcoder {
    data class Call(
        val kind: String,
        val plan: DisplayPlan? = null,
        val options: PosterOptions? = null,
        val inputMime: AcceptedMime? = null,
        val maxBytes: Long? = null,
    )

    override val ready = true
    val calls = CopyOnWriteArrayList<Call>()
    private val runningNow = AtomicInteger()
    private val mostAtOnce = AtomicInteger()

    /** When set, jobs wait for it before writing. */
    @Volatile
    var gate: CountDownLatch? = null

    val running get() = runningNow.get()
    val maxRunning get() = mostAtOnce.get()

    override fun makeDisplay(input: Path, inputMime: AcceptedMime, output: Path, plan: DisplayPlan, maxBytes: Long, cancel: CancelToken) {
        calls += Call("display", plan = plan, inputMime = inputMime, maxBytes = maxBytes)
        val bytes = when {
            plan.ffmpeg != null && displayBytes != null -> ByteArray(minOf(displayBytes.toLong(), maxBytes + 1).toInt())
            plan.ffmpeg != null -> "fake ${plan.ffmpeg.format.wire}".toByteArray()
            heicJpeg != null -> Media.jpeg(width = heicJpeg.width, height = heicJpeg.height)
            else -> "fake jpeg from heic".toByteArray()
        }
        work(output, bytes, cancel)
    }

    override fun makePoster(input: Path, output: Path, options: PosterOptions, cancel: CancelToken) {
        calls += Call("poster", options = options)
        work(output, posterBytes?.let(::ByteArray) ?: "fake poster jpeg".toByteArray(), cancel)
    }

    fun displayCalls() = calls.filter { it.kind == "display" }

    private fun work(output: Path, bytes: ByteArray, cancel: CancelToken) {
        mostAtOnce.accumulateAndGet(runningNow.incrementAndGet(), ::maxOf)
        try {
            Files.write(output, ByteArray(0))
            gate?.let { latch ->
                while (!latch.await(10, TimeUnit.MILLISECONDS)) {
                    cancel.throwIfCancelled()
                }
            }
            Thread.sleep(5)
            if (fail) {
                throw IllegalStateException(failure())
            }
            if (cancel.cancelled) {
                throw CancelledException()
            }
            Files.write(output, bytes)
        } finally {
            runningNow.decrementAndGet()
        }
    }
}
