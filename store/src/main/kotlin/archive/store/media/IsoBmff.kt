package archive.store.media

import archive.grant.GrantValues
import archive.store.disk.Durable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Instant

data class MovieTrack(val handler: String, val codec: String?)

/** What the store reads from an MP4, MOV or M4A header. */
data class MovieInfo(
    val tracks: List<MovieTrack>,
    /** mvhd creation_time (UTC); null when unset or past the year 9999. */
    val creationTime: Instant?,
    /** com.apple.quicktime.creationdate exactly as written (local time with its offset). */
    val appleCreationDate: String?,
    val durationSeconds: Double?,
)

/**
 * Reads ISO base media files (MP4, MOV, M4A) box by box, loading only the
 * moov box. Malformed boxes end the reading instead of throwing.
 */
object IsoBmff {
    /** Larger movie headers are refused rather than read into memory. */
    const val MAX_MOOV_BYTES = 64 * 1024 * 1024
    private const val MAX_TOP_LEVEL_BOXES = 100_000
    private const val SECONDS_1904_TO_1970 = 2_082_844_800L
    private const val APPLE_CREATION_DATE = "com.apple.quicktime.creationdate"
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    /** A box inside a buffer: its type and its body, [start, end). */
    class Box(val type: String, val start: Int, val end: Int)

    /** A top-level box: its type and where its body is in the file. */
    class FileBox(val type: String, val bodyStart: Long, val bodyLength: Long)

    /** The file's top-level boxes, in order. Ends at the first one that doesn't fit in the file. */
    fun topLevelBoxes(channel: FileChannel): Sequence<FileBox> = sequence {
        val size = channel.size()
        var offset = 0L
        repeat(MAX_TOP_LEVEL_BOXES) {
            if (offset + 8 > size) {
                return@sequence
            }
            val header = Durable.readAt(channel, offset, 16)
            val buffer = ByteBuffer.wrap(header)
            var boxSize = buffer.getInt(0).toLong() and 0xffffffffL
            var headerSize = 8
            when (boxSize) {
                1L -> {
                    if (header.size < 16) {
                        return@sequence
                    }
                    boxSize = buffer.getLong(8)
                    headerSize = 16
                }
                0L -> boxSize = size - offset
            }
            if (boxSize < headerSize || boxSize > size - offset) {
                return@sequence
            }
            yield(FileBox(fourcc(header, 4), offset + headerSize, boxSize - headerSize))
            offset += boxSize
        }
    }

    /** A top-level box's body, or null when it is longer than max. */
    fun readBody(channel: FileChannel, box: FileBox, max: Int): ByteArray? {
        if (box.bodyLength > max) {
            return null
        }
        return Durable.readAt(channel, box.bodyStart, box.bodyLength.toInt()).takeIf { it.size.toLong() == box.bodyLength }
    }

    /** Null when there is no moov box (a cut-short file) or it is too big. */
    fun readMovie(file: Path): MovieInfo? = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        for (box in topLevelBoxes(channel)) {
            if (box.type == "moov") {
                return readBody(channel, box, MAX_MOOV_BYTES)?.let(::parseMoov)
            }
        }
        null
    }

    /** The body of a moov box. */
    fun parseMoov(bytes: ByteArray): MovieInfo {
        val buffer = ByteBuffer.wrap(bytes)
        val tracks = mutableListOf<MovieTrack>()
        var creationTime: Instant? = null
        var durationSeconds: Double? = null
        for (box in children(buffer, 0, bytes.size)) {
            when (box.type) {
                "mvhd" -> readMvhd(buffer, box).let { (created, duration) ->
                    creationTime = created
                    durationSeconds = duration
                }
                "trak" -> readTrack(buffer, box)?.let(tracks::add)
            }
        }
        val moov = Box("moov", 0, bytes.size)
        val appleDate = findMeta(buffer, moov).firstNotNullOfOrNull { meta ->
            readAppleValues(buffer, meta)[APPLE_CREATION_DATE]?.trim()?.ifEmpty { null }
        }
        return MovieInfo(tracks, creationTime, appleDate, durationSeconds)
    }

    private fun fourcc(bytes: ByteArray, at: Int): String = String(bytes, at, 4, StandardCharsets.ISO_8859_1)

    fun fourcc(buffer: ByteBuffer, at: Int): String = String(buffer.array(), at, 4, StandardCharsets.ISO_8859_1)

    /** The child boxes of buffer[start, end). Stops at the first malformed box. */
    fun children(buffer: ByteBuffer, start: Int, end: Int): Sequence<Box> = sequence {
        var offset = start
        while (offset + 8 <= end) {
            var size = buffer.getInt(offset).toLong() and 0xffffffffL
            val type = fourcc(buffer, offset + 4)
            var header = 8
            if (size == 1L) {
                if (offset + 16 > end) {
                    return@sequence
                }
                size = buffer.getLong(offset + 8)
                if (size < 0 || size > end - offset) {
                    return@sequence
                }
                header = 16
            } else if (size == 0L) {
                size = (end - offset).toLong()
            }
            if (size < header || offset + size > end) {
                return@sequence
            }
            yield(Box(type, offset + header, (offset + size).toInt()))
            offset += size.toInt()
        }
    }

    fun child(buffer: ByteBuffer, parent: Box, type: String): Box? =
        children(buffer, parent.start, parent.end).firstOrNull { it.type == type }

    private fun readMvhd(buffer: ByteBuffer, box: Box): Pair<Instant?, Double?> {
        val length = box.end - box.start
        if (length < 20) {
            return null to null
        }
        val version = buffer.get(box.start).toInt()
        val creation: Long
        val timescale: Long
        val duration: Long
        if (version == 1 && length >= 32) {
            creation = buffer.getLong(box.start + 4)
            timescale = buffer.getInt(box.start + 20).toLong() and 0xffffffffL
            duration = buffer.getLong(box.start + 24)
        } else if (version == 0) {
            creation = buffer.getInt(box.start + 4).toLong() and 0xffffffffL
            timescale = buffer.getInt(box.start + 12).toLong() and 0xffffffffL
            duration = buffer.getInt(box.start + 16).toLong() and 0xffffffffL
        } else {
            return null to null
        }
        val unix = creation - SECONDS_1904_TO_1970
        val created = if (creation > 0 && unix <= GrantValues.MAX_EPOCH_SECONDS) Instant.ofEpochSecond(unix) else null
        val seconds = if (timescale > 0 && duration in 1 until MAX_SAFE_INTEGER) duration.toDouble() / timescale else null
        return created to seconds
    }

    private fun readTrack(buffer: ByteBuffer, trak: Box): MovieTrack? {
        val mdia = child(buffer, trak, "mdia") ?: return null
        val hdlr = child(buffer, mdia, "hdlr")
        if (hdlr == null || hdlr.end - hdlr.start < 12) {
            return null
        }
        val handler = fourcc(buffer, hdlr.start + 8)
        val stsd = child(buffer, mdia, "minf")?.let { child(buffer, it, "stbl") }?.let { child(buffer, it, "stsd") }
        val codec = if (stsd != null && stsd.end - stsd.start >= 16 && buffer.getInt(stsd.start + 4) != 0) {
            fourcc(buffer, stsd.start + 12)
        } else {
            null
        }
        return MovieTrack(handler, codec)
    }

    /** QuickTime writes moov/meta as a plain box; ISO files make it a full box (4 more header bytes). */
    private fun metaBody(buffer: ByteBuffer, meta: Box): Box =
        if (meta.end - meta.start >= 8 && fourcc(buffer, meta.start + 4) == "hdlr") meta else Box(meta.type, meta.start + 4, meta.end)

    private fun readAppleValues(buffer: ByteBuffer, meta: Box): Map<String, String> {
        val body = metaBody(buffer, meta)
        if (body.start > body.end) {
            return emptyMap()
        }
        val keys = child(buffer, body, "keys")
        val ilst = child(buffer, body, "ilst")
        if (keys == null || ilst == null || keys.end - keys.start < 8) {
            return emptyMap()
        }
        val names = mutableListOf<String>()
        val count = buffer.getInt(keys.start + 4).toLong() and 0xffffffffL
        var offset = keys.start + 8
        var index = 0L
        while (index < count && offset + 8 <= keys.end) {
            val size = buffer.getInt(offset).toLong() and 0xffffffffL
            if (size < 8 || offset + size > keys.end) {
                break
            }
            names += String(buffer.array(), offset + 8, size.toInt() - 8, StandardCharsets.UTF_8)
            offset += size.toInt()
            index += 1
        }
        val values = mutableMapOf<String, String>()
        for (item in children(buffer, ilst.start, ilst.end)) {
            val itemIndex = ByteBuffer.wrap(item.type.toByteArray(StandardCharsets.ISO_8859_1)).getInt(0).toLong() and 0xffffffffL
            val name = if (itemIndex in 1..names.size.toLong()) names[(itemIndex - 1).toInt()] else null
            val data = child(buffer, item, "data")
            if (name == null || data == null || data.end - data.start < 8) {
                continue
            }
            if (buffer.getInt(data.start) and 0xffffff == 1) {
                values[name] = String(buffer.array(), data.start + 8, data.end - data.start - 8, StandardCharsets.UTF_8)
            }
        }
        return values
    }

    private fun findMeta(buffer: ByteBuffer, moov: Box): List<Box> = listOfNotNull(
        child(buffer, moov, "meta"),
        child(buffer, moov, "udta")?.let { child(buffer, it, "meta") },
    )
}
