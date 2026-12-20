package archive.store.media

import archive.store.disk.Durable
import com.drew.imaging.jpeg.JpegMetadataReader
import com.drew.metadata.jpeg.JpegDirectory
import com.drew.metadata.jpeg.JpegReader
import java.io.ByteArrayOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** A picture's size in pixels. */
data class PictureSize(val width: Int, val height: Int) {
    override fun toString() = "${width}x$height"

    companion object {
        /** A JPEG's size from its frame header; null when there isn't one. */
        fun ofJpeg(file: Path): PictureSize? = try {
            Files.newInputStream(file).buffered().use { JpegMetadataReader.readMetadata(it, listOf(JpegReader())) }
                .getFirstDirectoryOfType(JpegDirectory::class.java)
                ?.let { PictureSize(it.imageWidth, it.imageHeight) }
        } catch (_: Exception) {
            null
        }
    }
}

/** The size a HEIF photo decodes to. cropped: a clean-aperture box may make it smaller. */
data class HeifPhoto(val size: PictureSize, val cropped: Boolean) {
    /** Whether a picture of this size is the whole photo, turned or not. */
    fun isWhole(made: PictureSize): Boolean {
        val both = listOf(made, PictureSize(made.height, made.width))
        return size in both || (cropped && both.any { it.width <= size.width && it.height <= size.height })
    }
}

/**
 * Reads the items of a HEIF/HEIC file's meta box: the primary item (the
 * photo) and the Exif item. Offsets and lengths come from the file, so each
 * one is checked against the bytes really there before anything is read.
 */
object Heif {
    const val MAX_EXIF_BYTES = 4 * 1024 * 1024
    private const val MAX_META_BYTES = 4 * 1024 * 1024
    private const val MAX_GRID_BYTES = 64

    /** More extents than any real photo's item has. */
    private const val MAX_EXTENTS = 64

    private class Meta(val buffer: ByteBuffer, val box: IsoBmff.Box) {
        fun child(type: String) = IsoBmff.child(buffer, box, type)
    }

    private class FullBox(val version: Int, val flags: Int, val body: ByteBuffer)

    private class Location(val method: Int, val baseOffset: Long, val extents: List<Pair<Long, Long>>)

    /** The primary item's size: a grid's output size (phones save photos as grids of tiles), otherwise its ispe. */
    fun photo(file: Path): HeifPhoto? = read(file) { channel, meta ->
        val id = primaryId(meta) ?: return@read null
        val properties = properties(meta, id)
        val ispe = properties.firstOrNull { it.type == "ispe" }?.let { ispe(meta.buffer, it) }
        if (itemType(meta, id) == "grid") {
            val grid = itemData(channel, meta, id, MAX_GRID_BYTES)?.let(::gridSize)
            (grid ?: ispe)?.let { HeifPhoto(it, cropped = false) }
        } else {
            ispe?.let { HeifPhoto(it, cropped = properties.any { it.type == "clap" }) }
        }
    }

    /** The Exif item's TIFF bytes, at most MAX_EXIF_BYTES. */
    fun exif(file: Path): ByteArray? = read(file) { channel, meta ->
        val id = items(meta).firstOrNull { it.second == "Exif" }?.first ?: return@read null
        val data = itemData(channel, meta, id, MAX_EXIF_BYTES) ?: return@read null
        if (data.size < 4) {
            return@read null
        }
        val start = 4 + (ByteBuffer.wrap(data).getInt(0).toLong() and 0xffffffffL)
        if (start < data.size) data.copyOfRange(start.toInt(), data.size) else null
    }

    private fun <T> read(file: Path, query: (FileChannel, Meta) -> T?): T? = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val box = IsoBmff.topLevelBoxes(channel).firstOrNull { it.type == "meta" } ?: return null
        val bytes = IsoBmff.readBody(channel, box, MAX_META_BYTES) ?: return null
        try {
            query(channel, Meta(ByteBuffer.wrap(bytes), IsoBmff.Box("meta", 4, bytes.size)))
        } catch (_: BufferUnderflowException) {
            null
        } catch (_: IndexOutOfBoundsException) {
            null
        }
    }

    private fun full(buffer: ByteBuffer, box: IsoBmff.Box): FullBox {
        val body = buffer.slice(box.start, box.end - box.start)
        val word = body.getInt()
        return FullBox(word ushr 24, word and 0xffffff, body)
    }

    private fun ByteBuffer.u8() = get().toInt() and 0xff

    private fun ByteBuffer.u16() = getShort().toInt() and 0xffff

    private fun ByteBuffer.u32() = getInt().toLong() and 0xffffffffL

    private fun ByteBuffer.id(wide: Boolean) = if (wide) u32() else u16().toLong()

    private fun ByteBuffer.number(bytes: Int): Long = when (bytes) {
        0 -> 0
        4 -> u32()
        8 -> getLong()
        else -> throw BufferUnderflowException()
    }

    private fun ByteBuffer.fourcc() = String(ByteArray(4).also(::get), StandardCharsets.ISO_8859_1)

    private fun primaryId(meta: Meta): Long? = meta.child("pitm")?.let { full(meta.buffer, it) }?.let { it.body.id(it.version != 0) }

    /** The item ids iinf lists, with their types. */
    private fun items(meta: Meta): Sequence<Pair<Long, String>> {
        val iinf = meta.child("iinf") ?: return emptySequence()
        val start = iinf.start + if (full(meta.buffer, iinf).version == 0) 6 else 8
        return IsoBmff.children(meta.buffer, start, iinf.end).filter { it.type == "infe" }.mapNotNull { infe ->
            val entry = full(meta.buffer, infe)
            if (entry.version < 2) {
                return@mapNotNull null
            }
            val id = entry.body.id(entry.version != 2)
            entry.body.u16()
            id to entry.body.fourcc()
        }
    }

    private fun itemType(meta: Meta, id: Long): String? = items(meta).firstOrNull { it.first == id }?.second

    /** Other items' extents are stepped over without reading them, so the work is bounded by iloc's own bytes. */
    private fun location(meta: Meta, id: Long): Location? {
        val iloc = meta.child("iloc") ?: return null
        val box = full(meta.buffer, iloc)
        val body = box.body
        val withMethod = box.version == 1 || box.version == 2
        val sizes = body.u8()
        val more = body.u8()
        val offsetSize = sizes ushr 4
        val lengthSize = sizes and 15
        val baseSize = more ushr 4
        val indexSize = if (withMethod) more and 15 else 0
        if (listOf(offsetSize, lengthSize, baseSize, indexSize).any { it !in FIELD_SIZES }) {
            return null
        }
        val extentBytes = indexSize + offsetSize + lengthSize
        val count = if (box.version < 2) body.u16().toLong() else body.u32()
        for (index in 0 until count) {
            val itemId = body.id(box.version == 2)
            val method = if (withMethod) body.u16() and 15 else 0
            body.u16()
            val base = body.number(baseSize)
            val extentCount = body.u16()
            if (itemId != id) {
                if (extentCount.toLong() * extentBytes > body.remaining()) {
                    return null
                }
                body.position(body.position() + extentCount * extentBytes)
                continue
            }
            if (extentCount > MAX_EXTENTS) {
                return null
            }
            val extents = List(extentCount) {
                body.number(indexSize)
                body.number(offsetSize) to body.number(lengthSize)
            }
            return Location(method, base, extents)
        }
        return null
    }

    /** The item's bytes, from the file (method 0) or from idat (method 1); null past max or past the bytes there. */
    private fun itemData(channel: FileChannel, meta: Meta, id: Long, max: Int): ByteArray? {
        val location = location(meta, id) ?: return null
        val idat = if (location.method == 1) meta.child("idat") ?: return null else null
        val available = idat?.let { (it.end - it.start).toLong() } ?: channel.size()
        val out = ByteArrayOutputStream()
        for ((offset, length) in location.extents) {
            if (location.baseOffset < 0 || offset < 0 || offset > Long.MAX_VALUE - location.baseOffset) {
                return null
            }
            val start = location.baseOffset + offset
            if (location.method > 1 || length <= 0 || length > max - out.size() || start > available - length) {
                return null
            }
            if (idat != null) {
                out.write(meta.buffer.array(), idat.start + start.toInt(), length.toInt())
            } else {
                out.write(Durable.readAt(channel, start, length.toInt()))
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /** The item's properties, in ipma's order. */
    private fun properties(meta: Meta, id: Long): List<IsoBmff.Box> {
        val iprp = meta.child("iprp") ?: return emptyList()
        val ipco = IsoBmff.child(meta.buffer, iprp, "ipco") ?: return emptyList()
        val wanted = IsoBmff.children(meta.buffer, iprp.start, iprp.end).filter { it.type == "ipma" }.firstNotNullOfOrNull { ipma ->
            val box = full(meta.buffer, ipma)
            val body = box.body
            val count = body.u32()
            var found: List<Int>? = null
            for (index in 0 until count) {
                val itemId = body.id(box.version >= 1)
                val indices = List(body.u8()) { if (box.flags and 1 != 0) body.u16() and 0x7fff else body.u8() and 0x7f }
                if (itemId == id) {
                    found = indices
                    break
                }
            }
            found
        } ?: return emptyList()
        val all = IsoBmff.children(meta.buffer, ipco.start, ipco.end).take(wanted.maxOrNull() ?: 0).toList()
        return wanted.filter { it >= 1 }.mapNotNull { all.getOrNull(it - 1) }
    }

    private fun ispe(buffer: ByteBuffer, box: IsoBmff.Box): PictureSize? {
        val body = full(buffer, box).body
        return size(body.u32(), body.u32())
    }

    /** ImageGrid: version, flags, rows - 1, columns - 1, then the output size in 16 or 32 bits. */
    private fun gridSize(data: ByteArray): PictureSize? {
        val body = ByteBuffer.wrap(data)
        body.u8()
        val wide = body.u8() and 1 != 0
        body.u16()
        return size(if (wide) body.u32() else body.u16().toLong(), if (wide) body.u32() else body.u16().toLong())
    }

    private val FIELD_SIZES = setOf(0, 4, 8)

    private fun size(width: Long, height: Long) =
        if (width in 1..Int.MAX_VALUE && height in 1..Int.MAX_VALUE) PictureSize(width.toInt(), height.toInt()) else null
}
