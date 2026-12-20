package archive.store.derivatives

import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.disk.AudioPlan
import archive.store.disk.DisplayPlan
import archive.store.disk.DisplayType
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.VideoPlan
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * ffmpeg's arguments, always as a list (never a shell string). The demuxer is
 * forced and only the file protocol is allowed, so ffmpeg never decides the
 * format itself or opens anything but the one file.
 */
object FfmpegArgs {
    const val POSTER_EDGE = 640
    const val DISPLAY_EDGE = 1920

    /** ffmpeg reads -fs through a double, so it refuses Long.MAX_VALUE (which rounds up past an int64); 2^62 is exact. */
    private const val MAX_FILE_SIZE = 1L shl 62
    private val COMMON = listOf("-nostdin", "-hide_banner", "-loglevel", "error", "-y")

    /** Keep this ffmpeg's version out of every copy: the muxer's and encoders' tags, and x264's SEI (its version and options). */
    private val NO_VERSION = listOf("-fflags", "+bitexact")
    private val NO_VIDEO_VERSION = listOf("-flags:v", "+bitexact")
    private val NO_AUDIO_VERSION = listOf("-flags:a", "+bitexact")
    private val NO_X264_VERSION = listOf("-bsf:v", "filter_units=remove_types=6")

    private fun input(file: Path, mime: AcceptedMime): List<String> {
        val demuxer = when (mime) {
            AcceptedMime.JPEG -> "jpeg_pipe"
            AcceptedMime.PNG -> "png_pipe"
            AcceptedMime.WEBP -> "webp_pipe"
            AcceptedMime.MP4, AcceptedMime.QUICKTIME, AcceptedMime.M4A, AcceptedMime.HEIC, AcceptedMime.HEIF -> "mov"
            else -> throw IllegalArgumentException("ffmpeg isn't used for ${mime.wire}.")
        }
        return listOf("-protocol_whitelist", "file", "-f", demuxer, "-i", "file:$file")
    }

    /** A video or audio copy; ffmpeg stops soon after the file reaches maxBytes (-fs), at most MAX_FILE_SIZE. */
    fun display(input: Path, inputMime: AcceptedMime, output: Path, plan: FfmpegPlan, maxBytes: Long): List<String> = buildList {
        addAll(COMMON)
        addAll(input(input, inputMime))
        if (plan.video != VideoPlan.NONE) {
            addAll(listOf("-map", "0:v:0"))
        }
        if (plan.audio != AudioPlan.NONE) {
            addAll(listOf("-map", "0:a:0"))
        }
        when (plan.video) {
            VideoPlan.COPY -> addAll(listOf("-c:v", "copy"))
            VideoPlan.H264 -> addAll(
                listOf(
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23", "-pix_fmt", "yuv420p", "-profile:v", "high",
                    "-vf",
                    "scale=w='min($DISPLAY_EDGE,iw)':h='min($DISPLAY_EDGE,ih)':force_original_aspect_ratio=decrease:force_divisible_by=2",
                ) + NO_VIDEO_VERSION + NO_X264_VERSION,
            )
            VideoPlan.NONE -> add("-vn")
        }
        when (plan.audio) {
            AudioPlan.COPY -> addAll(listOf("-c:a", "copy"))
            AudioPlan.AAC -> addAll(listOf("-c:a", "aac", "-b:a", "160k", "-ac", "2") + NO_AUDIO_VERSION)
            AudioPlan.NONE -> add("-an")
        }
        val format = if (plan.format == OutputFormat.MP4) "mp4" else "ipod"
        addAll(listOf("-sn", "-dn", "-movflags", "+faststart", "-fs", minOf(maxBytes, MAX_FILE_SIZE).toString()))
        addAll(NO_VERSION)
        addAll(listOf("-f", format, "file:$output"))
    }

    /**
     * A full-size JPEG of a HEIC/HEIF photo; ffmpeg picks the main picture and
     * applies its rotation. Before 8.1, ffmpeg picks one tile of a tiled photo,
     * so the store checks the JPEG's size (Derivatives).
     */
    fun heicToJpeg(input: Path, inputMime: AcceptedMime, output: Path): List<String> =
        COMMON + input(input, inputMime) +
            listOf("-frames:v", "1", "-c:v", "mjpeg", "-pix_fmt", "yuvj420p", "-q:v", "2") + NO_VIDEO_VERSION + NO_VERSION +
            listOf("-f", "image2", "-update", "1", "file:$output")

    private val ORIENTATION_FILTERS = mapOf(
        2 to listOf("hflip"),
        3 to listOf("hflip", "vflip"),
        4 to listOf("vflip"),
        5 to listOf("transpose=0"),
        6 to listOf("transpose=1"),
        7 to listOf("transpose=3"),
        8 to listOf("transpose=2"),
    )

    fun poster(input: Path, output: Path, options: PosterOptions): List<String> = buildList {
        val isVideo = options.inputMime.kind == AssetKind.VIDEO
        addAll(COMMON)
        if (isVideo && options.seekSeconds != null && options.seekSeconds > 0) {
            addAll(listOf("-ss", String.format(Locale.ROOT, "%.3f", options.seekSeconds)))
        }
        if (!isVideo) {
            add("-noautorotate")
        }
        addAll(input(input, options.inputMime))
        val filters = if (isVideo) mutableListOf() else ORIENTATION_FILTERS[options.orientation ?: 1].orEmpty().toMutableList()
        filters += "scale=w=$POSTER_EDGE:h=$POSTER_EDGE:force_original_aspect_ratio=decrease"
        addAll(listOf("-map", "0:v:0", "-frames:v", "1", "-vf", filters.joinToString(",")))
        addAll(listOf("-c:v", "mjpeg", "-pix_fmt", "yuvj420p", "-q:v", "5"))
        addAll(NO_VIDEO_VERSION + NO_VERSION)
        addAll(listOf("-f", "image2", "-update", "1", "file:$output"))
    }
}

/** ffmpeg failed; the message holds its last lines, which can name paths, so it goes only to the store's own log and info.json. */
class FfmpegException(message: String) : RuntimeException(message)

/** Runs ffmpeg as a child process with a time limit, an empty environment and the tmp dir as its folder. */
class FfmpegTranscoder(private val ffmpeg: Path, override val fingerprint: String) : Transcoder {
    override val ready = true

    override fun makeDisplay(input: Path, inputMime: AcceptedMime, output: Path, plan: DisplayPlan, maxBytes: Long, cancel: CancelToken) {
        when (plan.type) {
            DisplayType.HEIC_TO_JPEG -> run(FfmpegArgs.heicToJpeg(input, inputMime, output), output, HEIC_TIMEOUT, cancel)
            DisplayType.FFMPEG -> {
                val args = FfmpegArgs.display(input, inputMime, output, requireNotNull(plan.ffmpeg), maxBytes)
                run(args, output, displayTimeout(Files.size(input)), cancel)
            }
            DisplayType.NONE -> throw IllegalArgumentException("Nothing to make.")
        }
        nonEmpty(output)
    }

    override fun makePoster(input: Path, output: Path, options: PosterOptions, cancel: CancelToken) {
        run(FfmpegArgs.poster(input, output, options), output, POSTER_TIMEOUT, cancel)
        nonEmpty(output)
    }

    /** Runs in the output's folder (the store's tmp/), so nothing ffmpeg might write lands anywhere else. */
    private fun run(args: List<String>, output: Path, timeout: Duration, cancel: CancelToken) {
        cancel.throwIfCancelled()
        val result = Processes.run(listOf(ffmpeg.toString()) + args, output.toAbsolutePath().parent, timeout, cancel)
        cancel.throwIfCancelled()
        when {
            result.timedOut -> throw FfmpegException("ffmpeg took longer than ${timeout.toMinutes()} min.")
            result.exitCode != 0 -> throw FfmpegException("ffmpeg failed (${result.exitCode}): ${result.lastLines(5)}")
        }
    }

    private fun nonEmpty(file: Path) {
        if (!Files.isRegularFile(file) || Files.size(file) == 0L) {
            throw FfmpegException("ffmpeg wrote an empty file.")
        }
    }

    private companion object {
        val POSTER_TIMEOUT: Duration = Duration.ofMinutes(2)
        val HEIC_TIMEOUT: Duration = Duration.ofMinutes(5)

        /** A big file gets more time: ten minutes plus a minute per 100 MB, at most six hours. */
        fun displayTimeout(bytes: Long): Duration =
            Duration.ofMinutes(minOf(6 * 60L, 10 + (bytes + 99_999_999) / 100_000_000))
    }
}

/** A child process run to the end, with its output's tail. */
object Processes {
    class Result(val exitCode: Int, val timedOut: Boolean, private val output: String) {
        fun lastLines(count: Int) = output.trim().lines().takeLast(count).joinToString(" | ")

        val text get() = output
    }

    private const val KEEP_OUTPUT_BYTES = 64 * 1024

    fun run(command: List<String>, workDir: Path, timeout: Duration, cancel: CancelToken? = null): Result {
        val builder = ProcessBuilder(command).directory(workDir.toFile()).redirectErrorStream(true)
        builder.environment().clear()
        val process = builder.start()
        process.outputStream.close()
        cancel?.onCancel { process.descendants().forEach(ProcessHandle::destroyForcibly); process.destroyForcibly() }
        val tail = Tail(KEEP_OUTPUT_BYTES)
        val reader = Thread.ofVirtual().start { process.inputStream.use { tail.readAll(it) } }
        val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.descendants().forEach(ProcessHandle::destroyForcibly)
            process.destroyForcibly().waitFor()
        }
        reader.join(Duration.ofSeconds(5))
        return Result(if (finished) process.exitValue() else -1, !finished, tail.text())
    }

    /** Keeps the last bytes of a stream. */
    private class Tail(private val keep: Int) {
        private val buffer = java.io.ByteArrayOutputStream()

        fun readAll(input: java.io.InputStream) {
            val chunk = ByteArray(8192)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) {
                    return
                }
                synchronized(this) {
                    buffer.write(chunk, 0, read)
                    if (buffer.size() > keep * 2) {
                        val bytes = buffer.toByteArray()
                        buffer.reset()
                        buffer.write(bytes, bytes.size - keep, keep)
                    }
                }
            }
        }

        fun text(): String = synchronized(this) { buffer.toString(Charsets.UTF_8).takeLast(keep) }
    }
}

/** What the store found about ffmpeg at start; the note goes to its log. */
data class TranscoderSetup(val transcoder: Transcoder, val note: String)

object FfmpegSetup {
    private val ENCODERS = listOf("libx264", "aac", "mjpeg")
    private val DECODERS = listOf("h264", "hevc", "mjpeg")

    /** filter_units drops x264's version from H.264 copies (FfmpegArgs). */
    private val BITSTREAM_FILTERS = listOf("filter_units")

    /** A line of -encoders or -decoders: six flag characters, then the name. */
    private val CODEC_LINE = Regex("^\\s*[A-Z.]{6}\\s+(\\S+)")

    /** "ffmpeg version 9.1 ..." or "ffmpeg version n8.1-7-g..."; a build from git ("N-118000-g...") has no number. */
    private val VERSION = Regex("^ffmpeg version n?(\\d+)\\.(\\d+)", RegexOption.MULTILINE)

    /** FFMPEG_PATH when set (and nothing else then), otherwise the first ffmpeg on PATH. */
    fun find(configured: String?, pathEnv: String?): Path? {
        if (configured != null) {
            return Path.of(configured).toAbsolutePath().takeIf(::executable)
        }
        return pathEnv.orEmpty().split(java.io.File.pathSeparatorChar)
            .filter { it.isNotEmpty() }
            .map { Path.of(it) }
            .filter { it.isAbsolute }
            .map { it.resolve("ffmpeg") }
            .firstOrNull(::executable)
    }

    /** Finds ffmpeg and checks it runs and has the codecs the copies need; otherwise the missing transcoder. */
    fun detect(configured: String?, pathEnv: String?, workDir: Path): TranscoderSetup {
        val found = find(configured, pathEnv) ?: return TranscoderSetup(
            Transcoder.Missing,
            (if (configured != null) "FFMPEG_PATH is not an executable file" else "no ffmpeg on PATH") +
                "; files that need a playable copy stay \"no playable copy yet\".",
        )
        val (version, encoders, decoders, filters) = listOf("-version", "-encoders", "-decoders", "-bsfs").map { output(found, it, workDir) }
        if (version == null || encoders == null || decoders == null || filters == null) {
            return TranscoderSetup(Transcoder.Missing, "ffmpeg did not run; playable copies are off.")
        }
        val missing = ENCODERS.filterNot { it in names(encoders) }.map { "$it encoder" } +
            DECODERS.filterNot { it in names(decoders) }.map { "$it decoder" } +
            BITSTREAM_FILTERS.filterNot { it in filters.lines().map(String::trim) }.map { "$it bitstream filter" }
        if (missing.isNotEmpty()) {
            return TranscoderSetup(Transcoder.Missing, "ffmpeg has no ${missing.joinToString(" or ")}; playable copies are off.")
        }
        val tiled = readsTiledHeic(version)
        val note = when (tiled) {
            true -> ""
            false -> " It is older than 8.1, so JPEG copies of tiled HEIC photos (as phones save them) fail."
            null -> " Its version couldn't be read; JPEG copies of tiled HEIC photos need ffmpeg 8.1 or later."
        }
        return TranscoderSetup(FfmpegTranscoder(found, fingerprint(version)), "ffmpeg found; playable copies are on.$note")
    }

    /** Before 8.1, ffmpeg writes one tile of a tiled photo (how phones save HEIC), so those copies fail (Derivatives). Null: no version number. */
    internal fun readsTiledHeic(version: String): Boolean? {
        val (major, minor) = VERSION.find(version)?.destructured?.toList()?.map(String::toInt) ?: return null
        return major > 8 || (major == 8 && minor >= 1)
    }

    private fun output(ffmpeg: Path, flag: String, workDir: Path): String? = runCatching {
        Processes.run(listOf(ffmpeg.toString(), "-hide_banner", flag), workDir, Duration.ofSeconds(15))
    }.getOrNull()?.takeIf { !it.timedOut && it.exitCode == 0 }?.text

    private fun names(listing: String): Set<String> = listing.lines().mapNotNull { CODEC_LINE.find(it)?.groupValues?.get(1) }.toSet()

    /** A hash of -version (version, build options, library versions), so nothing from it, paths included, is written down. */
    private fun fingerprint(version: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(version.toByteArray(Charsets.UTF_8)))

    private fun executable(file: Path) = Files.isRegularFile(file) && Files.isExecutable(file)
}
