package archive.store.media

import archive.store.disk.Durable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Finds the EXIF block of a PNG or WebP by its chunks. Each length the file
 * claims is checked against the bytes really there, and the block is at most
 * Heif.MAX_EXIF_BYTES, before it is read.
 */
object ExifBlocks {
    private const val MAX_CHUNKS = 100_000
    private val PREAMBLE = "Exif\u0000\u0000".toByteArray(StandardCharsets.ISO_8859_1)

    /** The eXIf chunk: 4-byte length, type, data, CRC, after the 8-byte signature. */
    fun png(file: Path): ByteArray? = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        var offset = 8L
        repeat(MAX_CHUNKS) {
            val header = Durable.readAt(channel, offset, 8)
            if (header.size < 8) {
                return null
            }
            val length = ByteBuffer.wrap(header).getInt(0).toLong() and 0xffffffffL
            if (length > channel.size() - offset - 12) {
                return null
            }
            when (String(header, 4, 4, StandardCharsets.ISO_8859_1)) {
                "eXIf" -> return read(channel, offset + 8, length)
                "IEND" -> return null
            }
            offset += 12 + length
        }
        null
    }

    /** The EXIF chunk inside RIFF, whose size is held to the file's real size. */
    fun webp(file: Path): ByteArray? = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val head = Durable.readAt(channel, 0, 12)
        if (head.size < 12) {
            return null
        }
        val end = minOf(channel.size(), 8 + littleEndian(head, 4))
        var offset = 12L
        repeat(MAX_CHUNKS) {
            if (offset + 8 > end) {
                return null
            }
            val header = Durable.readAt(channel, offset, 8)
            val length = littleEndian(header, 4)
            if (length > end - offset - 8) {
                return null
            }
            if (String(header, 0, 4, StandardCharsets.ISO_8859_1) == "EXIF") {
                return read(channel, offset + 8, length)
            }
            offset += 8 + length + (length and 1)
        }
        null
    }

    /** Some writers keep JPEG's "Exif\0\0" in front of the TIFF bytes. */
    fun withoutPreamble(bytes: ByteArray): ByteArray =
        if (bytes.size >= PREAMBLE.size && bytes.copyOf(PREAMBLE.size).contentEquals(PREAMBLE)) bytes.copyOfRange(PREAMBLE.size, bytes.size) else bytes

    private fun read(channel: FileChannel, position: Long, length: Long): ByteArray? =
        if (length in 1..Heif.MAX_EXIF_BYTES) Durable.readAt(channel, position, length.toInt()) else null

    private fun littleEndian(bytes: ByteArray, at: Int) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(at).toLong() and 0xffffffffL
}
