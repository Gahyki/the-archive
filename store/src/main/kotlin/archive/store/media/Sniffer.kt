package archive.store.media

import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.ErrorCode
import archive.store.disk.Durable
import archive.store.http.StoreException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption

class UnsupportedFile(message: String) : StoreException(415, ErrorCode.UNSUPPORTED_TYPE, message)

/** What the first bytes say: a plain type, or an MP4, MOV or M4A whose tracks decide video or audio. */
sealed interface StartVerdict {
    data class Plain(val mime: AcceptedMime) : StartVerdict

    data class Movie(val quickTime: Boolean) : StartVerdict
}

data class Sniffed(val mime: AcceptedMime, val movie: MovieInfo?) {
    val kind: AssetKind get() = mime.kind
}

/**
 * Decides a file's type from its bytes alone, never its name or the type the
 * client declared. Only the accepted types get through; anything else (HTML,
 * SVG, scripts, archives, executables, other media) is refused.
 */
object Sniffer {
    /** The first look happens once this many bytes (or the whole file) have arrived. */
    const val START_BYTES = 4100
    private const val HEAD_BYTES = 64 * 1024
    private const val MAX_ID3_TAGS = 4

    private val H264 = setOf("avc1", "avc3")
    private val HEVC = setOf("hvc1", "hev1", "dvh1", "dvhe")
    private val HEIC_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs")
    private val HEIF_BRANDS = setOf("mif1", "msf1")
    private val AVIF_BRANDS = setOf("avif", "avis")
    private val REFUSED_BRANDS = AVIF_BRANDS + setOf("crx", "jxl")
    private val OLD_QUICKTIME_BOXES = setOf("moov", "mdat", "wide", "free")

    /** The web, the api and the store say it the same way; the page already lists the types Archive takes. */
    const val REFUSED = "This type of file isn't accepted."

    fun isH264(codec: String?) = codec in H264

    fun isHevc(codec: String?) = codec in HEVC

    /**
     * The first look at an upload's bytes: head is the start of the file,
     * complete says whether it is the whole file. An MP3 whose ID3 tag runs
     * past head passes for now; the whole-file check looks again.
     */
    fun sniffStart(head: ByteArray, complete: Boolean): StartVerdict {
        val verdict = classify(head)
        if (verdict !is Id3) {
            return verdict as? StartVerdict ?: throw UnsupportedFile(REFUSED)
        }
        if (verdict.end + 10 > head.size) {
            return if (complete) throw UnsupportedFile(REFUSED) else StartVerdict.Plain(AcceptedMime.MP3)
        }
        val rest = head.copyOfRange(verdict.end.toInt(), head.size)
        if (classify(rest) is Id3) {
            return StartVerdict.Plain(AcceptedMime.MP3)
        }
        return audioFrames(rest, 0) ?: throw UnsupportedFile(REFUSED)
    }

    /** The real type of a whole file. Throws UnsupportedFile for anything not accepted. */
    fun sniffFile(file: Path): Sniffed = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val head = Durable.readAt(channel, 0, HEAD_BYTES)
        var verdict = classify(head)
        var tags = 0
        while (verdict is Id3 && tags < MAX_ID3_TAGS) {
            val end = verdict.end
            val window = Durable.readAt(channel, end, HEAD_BYTES)
            val next = classify(window)
            verdict = if (next is Id3) Id3(end + next.end) else audioFrames(window, 0)
            tags += 1
        }
        when (verdict) {
            is StartVerdict.Plain -> Sniffed(verdict.mime, null)
            is StartVerdict.Movie -> sniffMovie(file, verdict.quickTime)
            else -> throw UnsupportedFile(REFUSED)
        }
    }

    private fun sniffMovie(file: Path, quickTime: Boolean): Sniffed {
        val movie = IsoBmff.readMovie(file)
            ?: throw UnsupportedFile("This video has no readable movie header; the file may be cut short.")
        val video = movie.tracks.firstOrNull { it.handler == "vide" }
        if (video != null) {
            if (!isH264(video.codec) && !isHevc(video.codec)) {
                throw UnsupportedFile("Only H.264 and HEVC video is accepted; this one is ${printable(video.codec)}.")
            }
            return Sniffed(if (quickTime) AcceptedMime.QUICKTIME else AcceptedMime.MP4, movie)
        }
        if (movie.tracks.any { it.handler == "soun" }) {
            return Sniffed(AcceptedMime.M4A, movie)
        }
        throw UnsupportedFile("This file has no video or audio track.")
    }

    /** An ID3v2 tag that ends at byte end; the audio frames start there. */
    private data class Id3(val end: Long)

    /** A StartVerdict, an Id3 tag to look past, or null for anything else. */
    private fun classify(bytes: ByteArray): Any? {
        fun at(index: Int, vararg expected: Int) = bytes.size >= index + expected.size &&
            expected.indices.all { (bytes[index + it].toInt() and 0xff) == expected[it] }
        fun text(index: Int, value: String) = at(index, *value.map { it.code }.toIntArray())
        return when {
            text(0, "%PDF-") -> StartVerdict.Plain(AcceptedMime.PDF)
            at(0, 0xff, 0xd8, 0xff) -> StartVerdict.Plain(AcceptedMime.JPEG)
            at(0, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) && text(12, "IHDR") -> StartVerdict.Plain(AcceptedMime.PNG)
            text(0, "RIFF") && text(8, "WEBP") && (text(12, "VP8 ") || text(12, "VP8L") || text(12, "VP8X")) ->
                StartVerdict.Plain(AcceptedMime.WEBP)
            text(4, "ftyp") -> classifyFtyp(bytes)
            bytes.size >= 8 && String(bytes, 4, 4, StandardCharsets.ISO_8859_1) in OLD_QUICKTIME_BOXES ->
                StartVerdict.Movie(quickTime = true)
            text(0, "ID3") && bytes.size >= 10 -> id3(bytes)
            else -> audioFrames(bytes, 0)
        }
    }

    private fun classifyFtyp(bytes: ByteArray): StartVerdict? {
        if (bytes.size < 12) {
            return null
        }
        val major = brand(bytes, 8) ?: return null
        val boxSize = ByteBuffer.wrap(bytes, 0, 4).getInt(0).toLong() and 0xffffffffL
        val end = minOf(boxSize, bytes.size.toLong()).toInt()
        val compatible = (16 until end - 3 step 4).mapNotNull { brand(bytes, it) }.toSet()
        return when {
            major in HEIC_BRANDS -> StartVerdict.Plain(AcceptedMime.HEIC)
            major in HEIF_BRANDS -> {
                val avif = compatible.any { it in AVIF_BRANDS } && compatible.none { it in HEIC_BRANDS }
                if (avif) null else StartVerdict.Plain(AcceptedMime.HEIF)
            }
            major in REFUSED_BRANDS || major.startsWith("3g") -> null
            major == "qt" -> StartVerdict.Movie(quickTime = true)
            else -> StartVerdict.Movie(quickTime = false)
        }
    }

    /** A four-character code as text, trailing spaces dropped; null unless it is printable ASCII. */
    private fun brand(bytes: ByteArray, at: Int): String? {
        if (at + 4 > bytes.size) {
            return null
        }
        val text = String(bytes, at, 4, StandardCharsets.ISO_8859_1)
        return if (text.all { it.code in 0x20..0x7e }) text.trimEnd() else null
    }

    private fun id3(bytes: ByteArray): Id3? {
        val version = bytes[3].toInt()
        val sizes = (6..9).map { bytes[it].toInt() and 0xff }
        if (version !in 2..4 || sizes.any { it >= 0x80 }) {
            return null
        }
        val size = sizes.fold(0L) { total, part -> (total shl 7) or part.toLong() }
        val footer = if (bytes[5].toInt() and 0x10 != 0) 10 else 0
        return Id3(10 + size + footer)
    }

    /**
     * MP3 (MPEG audio layer III) or ADTS AAC frames starting at at. The frame
     * after the first must also be one when the bytes reach it.
     */
    private fun audioFrames(bytes: ByteArray, at: Int): StartVerdict? {
        for ((mime, frameLength) in listOf(AcceptedMime.MP3 to ::mp3FrameLength, AcceptedMime.AAC to ::adtsFrameLength)) {
            val length = frameLength(bytes, at) ?: continue
            val next = at + length
            if (next + 4 <= bytes.size && frameLength(bytes, next) == null) {
                continue
            }
            return StartVerdict.Plain(mime)
        }
        return null
    }

    private val MP3_BITRATES_V1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val MP3_BITRATES_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
    private val MP3_RATES = mapOf(
        3 to intArrayOf(44100, 48000, 32000),
        2 to intArrayOf(22050, 24000, 16000),
        0 to intArrayOf(11025, 12000, 8000),
    )

    private fun mp3FrameLength(bytes: ByteArray, at: Int): Int? {
        if (at + 4 > bytes.size) {
            return null
        }
        val b1 = bytes[at + 1].toInt() and 0xff
        val b2 = bytes[at + 2].toInt() and 0xff
        val version = (b1 shr 3) and 3
        val layer = (b1 shr 1) and 3
        val bitrateIndex = b2 shr 4
        val rateIndex = (b2 shr 2) and 3
        if ((bytes[at].toInt() and 0xff) != 0xff || (b1 and 0xe0) != 0xe0 || version == 1 || layer != 1 ||
            bitrateIndex !in 1..14 || rateIndex == 3
        ) {
            return null
        }
        val bitrate = (if (version == 3) MP3_BITRATES_V1 else MP3_BITRATES_V2)[bitrateIndex] * 1000
        val rate = MP3_RATES.getValue(version)[rateIndex]
        val padding = (b2 shr 1) and 1
        return (if (version == 3) 144 else 72) * bitrate / rate + padding
    }

    private fun adtsFrameLength(bytes: ByteArray, at: Int): Int? {
        if (at + 7 > bytes.size) {
            return null
        }
        val b = IntArray(6) { bytes[at + it].toInt() and 0xff }
        if (b[0] != 0xff || (b[1] and 0xf6) != 0xf0 || ((b[2] shr 2) and 0xf) >= 13) {
            return null
        }
        val length = ((b[3] and 3) shl 11) or (b[4] shl 3) or (b[5] shr 5)
        return if (length >= 7) length else null
    }

    private fun printable(code: String?): String =
        if (code != null && code.length == 4 && code.all { it.code in 0x20..0x7e }) code.trim() else "unknown"
}
