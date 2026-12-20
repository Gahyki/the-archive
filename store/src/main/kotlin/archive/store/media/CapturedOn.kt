package archive.store.media

import archive.store.contract.AcceptedMime
import archive.store.contract.PartialDate
import archive.store.contract.PartialDates
import com.drew.imaging.jpeg.JpegMetadataReader
import com.drew.lang.ByteArrayReader
import com.drew.metadata.Metadata
import com.drew.metadata.exif.ExifIFD0Directory
import com.drew.metadata.exif.ExifReader
import com.drew.metadata.exif.ExifSubIFDDirectory
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset

data class PhotoMetadata(val capturedOn: PartialDate?, val orientation: Int?) {
    companion object {
        val NONE = PhotoMetadata(null, null)
    }
}

/**
 * When a photo or clip was taken, from the file's own metadata, as the local
 * day written there: EXIF dates are text, so the store's own time zone never
 * moves the day.
 */
object CapturedOn {
    /** EXIF sits near the start of a JPEG; its segments are at most 64 KiB each. */
    private const val MAX_JPEG_READ_BYTES = 16L * 1024 * 1024
    private val DATE_TEXT = Regex("""^\s*(\d{4})[:-](\d{2})[:-](\d{2})""")
    private val log = LoggerFactory.getLogger(CapturedOn::class.java)

    /** A date as written ("2010:06:15 ..." or "2010-06-15T..."); a zero month or day makes it less precise. */
    fun partialDateFromText(text: String?): PartialDate? {
        val match = text?.let(DATE_TEXT::find) ?: return null
        val (year, month, day) = match.destructured.toList().map(String::toInt)
        val date = when {
            month == 0 -> PartialDate(year)
            day == 0 -> PartialDate(year, month)
            else -> PartialDate(year, month, day)
        }
        return date.takeIf(PartialDates::isValid)
    }

    /**
     * EXIF DateTimeOriginal, else DateTimeDigitized (CreateDate), and the
     * orientation. Only JPEG goes to metadata-extractor as a stream (its
     * lengths are 16-bit); for the others the store finds the EXIF block
     * itself, so a length the file claims never sizes an allocation.
     */
    fun readPhoto(file: Path, mime: AcceptedMime): PhotoMetadata {
        val metadata = try {
            when (mime) {
                AcceptedMime.JPEG ->
                    BufferedInputStream(Bounded(Files.newInputStream(file), MAX_JPEG_READ_BYTES)).use { JpegMetadataReader.readMetadata(it, listOf(ExifReader())) }
                AcceptedMime.HEIC, AcceptedMime.HEIF -> exif(Heif.exif(file))
                AcceptedMime.WEBP -> exif(ExifBlocks.webp(file))
                AcceptedMime.PNG -> exif(ExifBlocks.png(file))
                else -> return PhotoMetadata.NONE
            }
        } catch (error: Exception) {
            log.debug("No metadata read from a {} file.", mime.wire, error)
            return PhotoMetadata.NONE
        }
        val exif = metadata.getDirectoriesOfType(ExifSubIFDDirectory::class.java)
        val captured = exif.firstNotNullOfOrNull { partialDateFromText(it.getString(ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL)) }
            ?: exif.firstNotNullOfOrNull { partialDateFromText(it.getString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED)) }
        val orientation = metadata.getDirectoriesOfType(ExifIFD0Directory::class.java)
            .firstNotNullOfOrNull { it.getInteger(ExifIFD0Directory.TAG_ORIENTATION) }
            ?.takeIf { it in 1..8 }
        return PhotoMetadata(captured, orientation)
    }

    /** com.apple.quicktime.creationdate (local, as written) first; otherwise mvhd's creation_time, which is UTC. */
    fun ofMovie(movie: MovieInfo): PartialDate? {
        partialDateFromText(movie.appleCreationDate)?.let { return it }
        val utc = movie.creationTime?.atOffset(ZoneOffset.UTC) ?: return null
        return PartialDate(utc.year, utc.monthValue, utc.dayOfMonth).takeIf(PartialDates::isValid)
    }

    private fun exif(tiff: ByteArray?): Metadata =
        Metadata().also { if (tiff != null) ExifReader().extract(ByteArrayReader(ExifBlocks.withoutPreamble(tiff)), it) }

    /** Ends the stream after limit bytes, skipped ones included. It can't be reset, so nothing buffers the whole file. */
    private class Bounded(input: InputStream, private var left: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (left <= 0) {
                return -1
            }
            return super.read().also { if (it >= 0) left -= 1 }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0) {
                return -1
            }
            return super.read(buffer, offset, minOf(length.toLong(), left).toInt()).also { if (it > 0) left -= it }
        }

        override fun skip(count: Long): Long = super.skip(minOf(count, left)).also { left -= it }

        override fun available(): Int = minOf(super.available().toLong(), left).toInt()

        override fun markSupported() = false
    }
}
