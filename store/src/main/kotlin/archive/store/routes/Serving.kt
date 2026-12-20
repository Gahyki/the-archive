package archive.store.routes

import java.nio.charset.StandardCharsets
import java.text.Normalizer

/** One "bytes=" range, inclusive. */
data class ByteRange(val start: Long, val end: Long) {
    val length get() = end - start + 1
}

/** What a Range header asks for. */
sealed interface RangeRequest {
    /** Serve the whole file: no header, a malformed one, or several ranges (which RFC 9110 lets a server ignore). */
    data object Whole : RangeRequest

    data object Unsatisfiable : RangeRequest

    data class Part(val range: ByteRange) : RangeRequest
}

object Ranges {
    private val SINGLE = Regex("^bytes=(\\d*)-(\\d*)$")

    fun parse(header: String?, size: Long): RangeRequest {
        val match = header?.trim()?.let(SINGLE::matchEntire) ?: return RangeRequest.Whole
        val (first, last) = match.destructured
        if (first.isEmpty() && last.isEmpty()) {
            return RangeRequest.Whole
        }
        if (first.isEmpty()) {
            val suffix = last.toLongOrNull() ?: return RangeRequest.Whole
            if (suffix == 0L || size == 0L) {
                return RangeRequest.Unsatisfiable
            }
            return RangeRequest.Part(ByteRange(maxOf(0, size - suffix), size - 1))
        }
        val start = first.toLongOrNull() ?: return RangeRequest.Whole
        val end = if (last.isEmpty()) Long.MAX_VALUE else last.toLongOrNull() ?: return RangeRequest.Whole
        if (end < start) {
            return RangeRequest.Whole
        }
        if (start >= size) {
            return RangeRequest.Unsatisfiable
        }
        return RangeRequest.Part(ByteRange(start, minOf(end, size - 1)))
    }
}

object ContentDisposition {
    private val UNSAFE = Regex("[\\p{Cc}\\\\/\"]")
    private val NOT_PRINTABLE_ASCII = Regex("[^\\x20-\\x7e]")
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~"

    /** RFC 6266: a plain ASCII fallback and the exact name UTF-8 encoded. Never a path. */
    fun of(type: String, filename: String): String {
        val cleaned = Normalizer.normalize(filename, Normalizer.Form.NFC).replace(UNSAFE, "_").trim().ifEmpty { "file" }
        val fallback = cleaned.replace(NOT_PRINTABLE_ASCII, "_").replace('%', '_').replace(';', '_')
        val encoded = buildString {
            for (byte in cleaned.toByteArray(StandardCharsets.UTF_8)) {
                val char = (byte.toInt() and 0xff).toChar()
                if (char in UNRESERVED) append(char) else append('%').append("%02X".format(byte.toInt() and 0xff))
            }
        }
        return "$type; filename=\"$fallback\"; filename*=UTF-8''$encoded"
    }
}
