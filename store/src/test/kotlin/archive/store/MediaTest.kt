package archive.store

import archive.store.contract.AcceptedMime
import archive.store.contract.PartialDate
import archive.store.contract.RenditionName
import archive.store.derivatives.FfmpegArgs
import archive.store.derivatives.FfmpegSetup
import archive.store.derivatives.Plans
import archive.store.derivatives.PosterOptions
import archive.store.disk.AudioPlan
import archive.store.disk.DerivativePlan
import archive.store.disk.DisplayPlan
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.PosterPlan
import archive.store.disk.StorePaths
import archive.store.disk.UploadIds
import archive.store.disk.VideoPlan
import archive.store.http.StoreException
import archive.store.media.CapturedOn
import archive.store.media.Heif
import archive.store.media.HeifPhoto
import archive.store.media.IsoBmff
import archive.store.media.MovieInfo
import archive.store.media.MovieTrack
import archive.store.media.PhotoMetadata
import archive.store.media.PictureSize
import archive.store.media.Sniffed
import archive.store.media.Sniffer
import archive.store.media.StartVerdict
import archive.store.media.UnsupportedFile
import archive.store.routes.ByteRange
import archive.store.routes.ContentDisposition
import archive.store.routes.RangeRequest
import archive.store.routes.Ranges
import archive.store.service.RenditionNames
import archive.store.testing.Media
import archive.store.testing.Media.Track
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.lang.management.ManagementFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.TimeZone
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The store's readers and rules on their own: sniffing, boxes, dates, plans, ffmpeg's arguments, ranges and names. */
class MediaTest {
    private val dir = createTempDirectory("archive-media-test-")
    private var counter = 0

    @AfterTest
    fun cleanup() = dir.toFile().deleteRecursively().let { }

    private fun file(bytes: ByteArray): Path = dir.resolve("f${++counter}").also { Files.write(it, bytes) }

    private fun sniff(bytes: ByteArray) = Sniffer.sniffFile(file(bytes))

    @Test
    fun `sniffing decides by bytes - every accepted format`() {
        val cases = listOf(
            Triple("PDF", Media.pdf(), AcceptedMime.PDF),
            Triple("JPEG", Media.jpeg(), AcceptedMime.JPEG),
            Triple("PNG", Media.png(), AcceptedMime.PNG),
            Triple("HEIC", Media.heicShell(), AcceptedMime.HEIC),
            Triple("HEIF (mif1)", Media.heicShell(brand = "mif1"), AcceptedMime.HEIF),
            Triple("MP3", Media.mp3(), AcceptedMime.MP3),
            Triple("MP3 with ID3", Media.mp3(id3 = true), AcceptedMime.MP3),
            Triple("MP3 with a 200 kB ID3 tag", Media.mp3(id3 = true, id3PadBytes = 200_000), AcceptedMime.MP3),
            Triple("AAC (ADTS)", Media.adts(), AcceptedMime.AAC),
            Triple("MP4 H.264", Media.movie(), AcceptedMime.MP4),
            Triple("MP4 HEVC, moov last", Media.movie(tracks = listOf(Track("vide", "hev1")), moovLast = true), AcceptedMime.MP4),
            Triple("MOV", Media.movie(brand = "qt", tracks = listOf(Track("vide", "hvc1"))), AcceptedMime.QUICKTIME),
            Triple("M4A", Media.movie(brand = "M4A", tracks = listOf(Track("soun", "mp4a"))), AcceptedMime.M4A),
            Triple("audio-only isom MP4", Media.movie(tracks = listOf(Track("soun", "mp4a"))), AcceptedMime.M4A),
            Triple("WebP", Media.webp(), AcceptedMime.WEBP),
        )
        for ((name, bytes, mime) in cases) {
            val sniffed = sniff(bytes)
            assertEquals(mime, sniffed.mime, name)
            assertEquals(mime.kind, sniffed.kind, name)
        }
    }

    @Test
    fun `sniffing refuses everything else, and video that isn't H264 or HEVC`() {
        val cases = listOf(
            "HTML" to Media.HTML,
            "SVG" to Media.SVG,
            "ZIP" to Media.ZIP,
            "ELF" to Media.ELF,
            "a script" to Media.SCRIPT,
            "AVIF" to Media.heicShell(brand = "avif"),
            "AVIF under mif1" to Media.heicShell(brand = "mif1", compatible = "mif1avif"),
            "3GP" to Media.movie(brand = "3gp4"),
            "MJPEG MOV" to Media.movie(brand = "qt", tracks = listOf(Track("vide", "jpeg"))),
            "MP4 without moov" to Media.movie(noMoov = true),
            "MP4 with no tracks" to Media.movie(tracks = emptyList()),
            "an ID3 tag with nothing after it" to Media.mp3(frames = 0, id3 = true),
            "an ID3 tag then HTML" to Media.concat(Media.mp3(frames = 0, id3 = true), Media.HTML),
            "MP3 frames then junk" to Media.concat(Media.mp3(frames = 1), Media.HTML),
            "empty" to ByteArray(0),
        )
        for ((name, bytes) in cases) {
            assertEquals(415, assertFailsWith<UnsupportedFile>(name) { sniff(bytes) }.status, name)
        }
        val mjpeg = assertFailsWith<UnsupportedFile> { sniff(Media.movie(brand = "qt", tracks = listOf(Track("vide", "jpeg")))) }
        assertEquals("Only H.264 and HEVC video is accepted; this one is jpeg.", mjpeg.publicMessage)
        val odd = assertFailsWith<UnsupportedFile> { sniff(Media.movie(tracks = listOf(Track("vide", "ÿ<\u0007>")))) }
        assertTrue(odd.publicMessage.endsWith("this one is unknown."), odd.publicMessage)
    }

    @Test
    fun `the first look - refuses known bad types at once, no kind yet for the MP4 family, an ID3 tag passes for now`() {
        assertFailsWith<UnsupportedFile> { Sniffer.sniffStart(Media.ZIP, complete = false) }
        assertFailsWith<UnsupportedFile> { Sniffer.sniffStart(ByteArray(5000) { 0x41 }, complete = false) }
        assertEquals(StartVerdict.Movie(quickTime = false), Sniffer.sniffStart(Media.movie().copyOf(4100), complete = false))
        assertEquals(StartVerdict.Movie(quickTime = true), Sniffer.sniffStart(Media.movie(brand = "qt").copyOf(200), complete = false))
        assertEquals(StartVerdict.Plain(AcceptedMime.PDF), Sniffer.sniffStart(Media.pdf().copyOf(20), complete = false))
        val bigTag = Media.mp3(id3 = true, id3PadBytes = 200_000)
        assertEquals(StartVerdict.Plain(AcceptedMime.MP3), Sniffer.sniffStart(bigTag.copyOf(4100), complete = false))
        assertFailsWith<UnsupportedFile> { Sniffer.sniffStart(Media.mp3(frames = 0, id3 = true), complete = true) }
    }

    @Test
    fun `WebP is shown as it is, with a poster from the image, and gives no date without EXIF`() {
        val sniffed = sniff(Media.webp())
        assertEquals(DerivativePlan(DisplayPlan.NONE, PosterPlan.IMAGE), Plans.plan(sniffed))
        assertEquals(null, CapturedOn.readPhoto(file(Media.webp()), AcceptedMime.WEBP).capturedOn)
    }

    @Test
    fun `WebP - the date comes from the EXIF chunk after the image, with or without the Exif preamble`() {
        for (preamble in listOf(false, true)) {
            val bytes = Media.webp(dateTimeOriginal = "2018:04:01 09:00:00", preamble = preamble)
            assertEquals(AcceptedMime.WEBP, sniff(bytes).mime)
            assertEquals(PartialDate(2018, 4, 1), CapturedOn.readPhoto(file(bytes), AcceptedMime.WEBP).capturedOn, "preamble=$preamble")
        }
    }

    /** Bytes this thread allocated while running block. */
    private fun allocatedBy(block: () -> Unit): Long {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val before = threads.currentThreadAllocatedBytes
        block()
        return threads.currentThreadAllocatedBytes - before
    }

    @Test
    fun `a tiny PNG, WebP or HEIC that claims a huge EXIF block allocates next to nothing`() {
        val claim = 300L * 1024 * 1024
        val cases = listOf(
            Triple("PNG", Media.pngClaimingExif(claim), AcceptedMime.PNG),
            Triple("WebP", Media.webpClaimingExif(riffSize = 400L * 1024 * 1024, exifLength = claim), AcceptedMime.WEBP),
            Triple("HEIC", Media.heicShell(dateTimeOriginal = "2018:08:08 08:08:08", exifLength = claim), AcceptedMime.HEIC),
        )
        CapturedOn.readPhoto(file(Media.png(dateTimeOriginal = "2014:04:04 04:04:04")), AcceptedMime.PNG)
        for ((name, bytes, mime) in cases) {
            assertEquals(mime, sniff(bytes).mime, name)
            val path = file(bytes)
            var read: PhotoMetadata? = null
            val allocated = allocatedBy { read = CapturedOn.readPhoto(path, mime) }
            assertEquals(PhotoMetadata.NONE, read, name)
            assertTrue(allocated < 8L * 1024 * 1024, "$name allocated $allocated bytes")
        }
        val overCap = Heif.MAX_EXIF_BYTES + 1
        val heic = Media.heicShell(dateTimeOriginal = "2018:08:08 08:08:08", exifPadBytes = overCap)
        assertNull(CapturedOn.readPhoto(file(heic), AcceptedMime.HEIC).capturedOn, "a real EXIF item over 4 MiB isn't read")
        val png = Media.png(dateTimeOriginal = "2014:04:04 04:04:04", exifPadBytes = overCap)
        assertNull(CapturedOn.readPhoto(file(png), AcceptedMime.PNG).capturedOn, "nor a real eXIf chunk over 4 MiB")
        assertEquals(PartialDate(2014, 4, 4), CapturedOn.readPhoto(file(Media.png(dateTimeOriginal = "2014:04:04 04:04:04", exifPadBytes = 1000)), AcceptedMime.PNG).capturedOn)
    }

    @Test
    fun `a HEIC with very many items and empty extents is read in time bounded by its size`() {
        val bytes = Media.heicCrowded(items = 60_000)
        assertTrue(bytes.size < 2 * 1024 * 1024, "${bytes.size} bytes")
        assertEquals(AcceptedMime.HEIC, sniff(bytes).mime)
        val path = file(bytes)
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            assertNull(CapturedOn.readPhoto(path, AcceptedMime.HEIC).capturedOn)
            assertNull(Heif.photo(path))
        }
    }

    @Test
    fun `HEIF sizes - a grid's output size, else the primary item's ispe, and nothing when neither is there`() {
        val grid = Media.heicGrid(width = 120, height = 64, tileWidth = 64, tileHeight = 64, columns = 2, rows = 1)
        assertEquals(AcceptedMime.HEIC, sniff(grid).mime)
        assertEquals(HeifPhoto(PictureSize(120, 64), cropped = false), Heif.photo(file(grid)))
        val noIspe = Media.heicGrid(width = 120, height = 64, tileWidth = 64, tileHeight = 64, columns = 2, rows = 1, gridIspe = null)
        assertEquals(PictureSize(120, 64), Heif.photo(file(noIspe))?.size, "the grid's own output size")
        assertNull(Heif.photo(file(Media.heicShell())), "no ispe")
        assertNull(Heif.photo(file(Media.pdf())))
        assertNull(Heif.photo(file(grid.copyOf(60))), "cut off inside meta")

        val photo = HeifPhoto(PictureSize(120, 64), cropped = false)
        assertTrue(photo.isWhole(PictureSize(120, 64)))
        assertTrue(photo.isWhole(PictureSize(64, 120)), "turned by irot or EXIF")
        assertFalse(photo.isWhole(PictureSize(64, 64)), "one tile")
        assertTrue(HeifPhoto(PictureSize(120, 64), cropped = true).isWhole(PictureSize(118, 62)), "cut by its clean aperture")
        assertFalse(HeifPhoto(PictureSize(120, 64), cropped = true).isWhole(PictureSize(122, 64)))
        assertEquals(PictureSize(300, 200), PictureSize.ofJpeg(file(Media.jpeg(width = 300, height = 200))))
        assertNull(PictureSize.ofJpeg(file(Media.pdf())))
    }

    @Test
    fun `HEIC is read past the first megabytes for its EXIF`() {
        val late = Media.heicShell(dateTimeOriginal = "2016:02:29 12:00:00", padBytes = 2 * 1024 * 1024)
        assertEquals(AcceptedMime.HEIC, sniff(late).mime)
        assertEquals(PartialDate(2016, 2, 29), CapturedOn.readPhoto(file(late), AcceptedMime.HEIC).capturedOn)
    }

    @Test
    fun `a moov box bigger than the cap isn't loaded`() {
        val name = file(Media.movie(noMoov = true))
        FileChannel.open(name, StandardOpenOption.WRITE).use { channel ->
            val size = channel.size()
            val header = ByteBuffer.allocate(8).putInt(8 + IsoBmff.MAX_MOOV_BYTES + 1).put("moov".toByteArray()).flip()
            channel.write(header, size)
            channel.write(ByteBuffer.wrap(byteArrayOf(0)), size + 8 + IsoBmff.MAX_MOOV_BYTES)
        }
        assertNull(IsoBmff.readMovie(name))
    }

    @Test
    fun `box reading - tracks, mvhd v0 and v1, the Apple creation date, 64-bit sizes, moov after mdat`() {
        val created = Instant.parse("2020-02-29T12:00:00Z")
        val v0 = IsoBmff.readMovie(file(Media.movie(creation = created, durationMs = 4500)))!!
        assertEquals(listOf(MovieTrack("vide", "avc1"), MovieTrack("soun", "mp4a")), v0.tracks)
        assertEquals(created, v0.creationTime)
        assertEquals(4.5, v0.durationSeconds)

        val v1 = IsoBmff.readMovie(file(Media.movie(creation = created, mvhdVersion = 1, moovLast = true)))!!
        assertEquals(created, v1.creationTime)

        val apple = IsoBmff.readMovie(file(Media.movie(brand = "qt", apple = mapOf("com.apple.quicktime.creationdate" to "2019-07-04T23:30:00-0700"))))!!
        assertEquals("2019-07-04T23:30:00-0700", apple.appleCreationDate)
        assertNull(apple.creationTime, "creation_time 0 means unset")

        val plain = Media.movie()
        val largeMdat = ByteBuffer.allocate(48).putInt(1).put("mdat".toByteArray()).putLong(48).array()
        val ftypLength = ByteBuffer.wrap(plain).getInt(0)
        val withLarge = Media.concat(plain.copyOfRange(0, ftypLength), largeMdat, plain.copyOfRange(ftypLength, plain.size))
        assertEquals(2, IsoBmff.readMovie(file(withLarge))?.tracks?.size)

        assertNull(IsoBmff.readMovie(file(Media.movie(noMoov = true))))
        val truncated = Media.movie(moovLast = true)
        assertNull(IsoBmff.readMovie(file(truncated.copyOf(truncated.size - 10))))
    }

    @Test
    fun `box reading stops at malformed boxes instead of throwing`() {
        val bad = Media.concat(Media.box("trak", byteArrayOf(0, 0, 0, 200.toByte(), 0x6d, 0x64, 0x69, 0x61)), ByteArray(3))
        assertEquals(emptyList(), IsoBmff.parseMoov(bad).tracks)
        val tooSmall = byteArrayOf(0, 0, 0, 3, 0x74, 0x72, 0x61, 0x6b)
        assertEquals(emptyList(), IsoBmff.parseMoov(tooSmall).tracks)
        val emptyMvhd = IsoBmff.parseMoov(Media.box("mvhd"))
        assertNull(emptyMvhd.creationTime, "an mvhd with no body, last in moov")
        assertNull(emptyMvhd.durationSeconds)
        assertNull(IsoBmff.parseMoov(Media.box("mvhd", ByteArray(19))).durationSeconds, "a version 0 mvhd cut short")
    }

    @Test
    fun `capture dates come from the text as written`() {
        assertEquals(PartialDate(2010, 6, 15), CapturedOn.partialDateFromText("2010:06:15 23:30:00"))
        assertEquals(PartialDate(2010, 6, 15), CapturedOn.partialDateFromText("2010-06-15T23:30:00-0700"))
        assertEquals(PartialDate(2010, 6), CapturedOn.partialDateFromText("2010:06:00 00:00:00"))
        assertEquals(PartialDate(2010), CapturedOn.partialDateFromText("2010:00:00 00:00:00"))
        for (bad in listOf("0000:00:00 00:00:00", "    :  :     :  :  ", "2010:02:30 10:00:00", "2010:13:01 00:00:00", null)) {
            assertNull(CapturedOn.partialDateFromText(bad), bad.toString())
        }
    }

    @Test
    fun `EXIF dates don't move with the store's time zone`() {
        val zone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
            val early = CapturedOn.readPhoto(file(Media.jpeg(dateTimeOriginal = "2010:06:15 00:30:00")), AcceptedMime.JPEG)
            assertEquals(PartialDate(2010, 6, 15), early.capturedOn)
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Pago_Pago"))
            val late = CapturedOn.readPhoto(file(Media.jpeg(dateTimeOriginal = "2010:06:15 23:30:00")), AcceptedMime.JPEG)
            assertEquals(PartialDate(2010, 6, 15), late.capturedOn)
        } finally {
            TimeZone.setDefault(zone)
        }
    }

    @Test
    fun `EXIF - DateTimeOriginal first, then CreateDate, the orientation, HEIC and PNG, and nothing without EXIF`() {
        val both = CapturedOn.readPhoto(
            file(Media.jpeg(dateTimeOriginal = "2011:01:01 10:00:00", createDate = "2012:02:02 10:00:00", orientation = 8)),
            AcceptedMime.JPEG,
        )
        assertEquals(PartialDate(2011, 1, 1), both.capturedOn)
        assertEquals(8, both.orientation)
        assertEquals(PartialDate(2012, 2, 2), CapturedOn.readPhoto(file(Media.jpeg(createDate = "2012:02:02 10:00:00")), AcceptedMime.JPEG).capturedOn)
        assertEquals(PartialDate(2018, 8, 8), CapturedOn.readPhoto(file(Media.heicShell(dateTimeOriginal = "2018:08:08 08:08:08")), AcceptedMime.HEIC).capturedOn)
        assertEquals(PartialDate(2014, 4, 4), CapturedOn.readPhoto(file(Media.png(dateTimeOriginal = "2014:04:04 04:04:04")), AcceptedMime.PNG).capturedOn)
        assertEquals(null, CapturedOn.readPhoto(file(Media.png()), AcceptedMime.PNG).capturedOn)
        val none = CapturedOn.readPhoto(file(Media.jpeg()), AcceptedMime.JPEG)
        assertEquals(null, none.capturedOn)
        assertEquals(null, none.orientation)
        assertEquals(null, CapturedOn.readPhoto(file(Media.HTML), AcceptedMime.JPEG).capturedOn, "unreadable bytes give nothing")
    }

    @Test
    fun `video dates - the Apple local date wins over mvhd, which is read as UTC`() {
        val base = MovieInfo(emptyList(), null, null, null)
        assertEquals(
            PartialDate(2019, 7, 4),
            CapturedOn.ofMovie(base.copy(appleCreationDate = "2019-07-04T23:30:00-0700", creationTime = Instant.parse("2019-07-05T06:30:00Z"))),
        )
        assertEquals(PartialDate(2019, 7, 5), CapturedOn.ofMovie(base.copy(creationTime = Instant.parse("2019-07-05T06:30:00Z"))))
        assertNull(CapturedOn.ofMovie(base))
    }

    @Test
    fun `copy plans for each format`() {
        fun plan(mime: AcceptedMime, vararg tracks: Pair<String, String>) = Plans.plan(
            Sniffed(mime, if (tracks.isEmpty()) null else MovieInfo(tracks.map { MovieTrack(it.first, it.second) }, null, null, null)),
        )
        val none = DisplayPlan.NONE
        assertEquals(DerivativePlan(none, PosterPlan.NONE), plan(AcceptedMime.PDF))
        assertEquals(DerivativePlan(none, PosterPlan.IMAGE), plan(AcceptedMime.JPEG))
        assertEquals(DerivativePlan(DisplayPlan.HEIC_TO_JPEG, PosterPlan.DISPLAY_IMAGE), plan(AcceptedMime.HEIC))
        assertEquals(DerivativePlan(none, PosterPlan.NONE), plan(AcceptedMime.MP3))
        assertEquals(DerivativePlan(none, PosterPlan.VIDEO), plan(AcceptedMime.MP4, "vide" to "avc1", "soun" to "mp4a"))
        assertEquals(none, plan(AcceptedMime.MP4, "vide" to "avc1").display)
        assertEquals(DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.COPY, OutputFormat.MP4)), plan(AcceptedMime.MP4, "vide" to "hvc1", "soun" to "mp4a").display)
        assertEquals(DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.COPY, AudioPlan.AAC, OutputFormat.MP4)), plan(AcceptedMime.MP4, "vide" to "avc1", "soun" to "ac-3").display)
        assertEquals(DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.COPY, AudioPlan.NONE, OutputFormat.MP4)), plan(AcceptedMime.QUICKTIME, "vide" to "avc1").display)
        assertEquals(DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A)), plan(AcceptedMime.M4A, "soun" to "alac").display)
        assertEquals(none, plan(AcceptedMime.M4A, "soun" to "mp4a").display)
    }

    @Test
    fun `ffmpeg arguments - a list, a forced demuxer, the file protocol only, faststart`() {
        val input = dir.resolve("original")
        val output = dir.resolve("y.mp4")
        val args = FfmpegArgs.display(input, AcceptedMime.QUICKTIME, output, FfmpegPlan(VideoPlan.H264, AudioPlan.AAC, OutputFormat.MP4), 123_456_789)
        fun List<String>.after(flag: String) = this[indexOf(flag) + 1]
        assertEquals("file", args.after("-protocol_whitelist"))
        assertEquals("mov", args.after("-f"))
        assertEquals("file:$input", args.after("-i"))
        assertEquals("libx264", args.after("-c:v"))
        assertEquals("yuv420p", args.after("-pix_fmt"))
        assertEquals("aac", args.after("-c:a"))
        assertEquals("+faststart", args.after("-movflags"))
        assertEquals("123456789", args.after("-fs"), "ffmpeg writes no more than the copy's hold")
        assertTrue(Regex("min\\(1920,iw\\).*min\\(1920,ih\\)").containsMatchIn(args.after("-vf")), "an H.264 copy fits in 1920 px")
        assertEquals("file:$output", args.last())
        assertEquals("mp4", args[args.size - 2])

        val unbounded = FfmpegArgs.display(input, AcceptedMime.QUICKTIME, output, FfmpegPlan(VideoPlan.H264, AudioPlan.AAC, OutputFormat.MP4), Long.MAX_VALUE)
        assertEquals("4611686018427387904", unbounded.after("-fs"), "ffmpeg refuses -fs 9223372036854775807")

        val remux = FfmpegArgs.display(input, AcceptedMime.QUICKTIME, output, FfmpegPlan(VideoPlan.COPY, AudioPlan.NONE, OutputFormat.MP4), 1)
        assertContains(remux, "-an")
        assertEquals("copy", remux.after("-c:v"))
        val m4a = FfmpegArgs.display(input, AcceptedMime.M4A, output, FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A), 1)
        assertContains(m4a, "-vn")
        assertEquals("ipod", m4a[m4a.size - 2])
        assertFailsWith<IllegalArgumentException> {
            FfmpegArgs.display(input, AcceptedMime.PDF, output, FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A), 1)
        }

        val heic = FfmpegArgs.heicToJpeg(input, AcceptedMime.HEIC, output)
        assertEquals("mov", heic.after("-f"))
        assertEquals("mjpeg", heic.after("-c:v"))

        val video = FfmpegArgs.poster(input, output, PosterOptions(AcceptedMime.MP4, 1.0, null))
        assertEquals("1.000", video.after("-ss"))
        assertFalse("-noautorotate" in video)
        val photo = FfmpegArgs.poster(input, output, PosterOptions(AcceptedMime.JPEG, null, 6))
        assertEquals("jpeg_pipe", photo.after("-f"))
        assertContains(photo, "-noautorotate")
        assertTrue(photo.after("-vf").startsWith("transpose=1,scale="), photo.after("-vf"))
    }

    @Test
    fun `ffmpeg arguments - every copy is bitexact, so it carries no ffmpeg or x264 version`() {
        val input = dir.resolve("original")
        val output = dir.resolve("y")
        fun List<String>.pairs() = zipWithNext().map { "${it.first} ${it.second}" }
        val copies = listOf(VideoPlan.H264, VideoPlan.COPY, VideoPlan.NONE).flatMap { video ->
            listOf(AudioPlan.AAC, AudioPlan.COPY, AudioPlan.NONE).filter { video != VideoPlan.NONE || it != AudioPlan.NONE }.map { audio ->
                "$video $audio" to FfmpegArgs.display(input, AcceptedMime.QUICKTIME, output, FfmpegPlan(video, audio, OutputFormat.MP4), 1)
            }
        } + listOf(
            "heic" to FfmpegArgs.heicToJpeg(input, AcceptedMime.HEIC, output),
            "video poster" to FfmpegArgs.poster(input, output, PosterOptions(AcceptedMime.MP4, 1.0, null)),
            "photo poster" to FfmpegArgs.poster(input, output, PosterOptions(AcceptedMime.PNG, null, 3)),
        )
        for ((name, args) in copies) {
            val pairs = args.pairs()
            val outputOptions = pairs.drop(pairs.indexOf("-i file:$input") + 1)
            assertTrue("-fflags +bitexact" in outputOptions, "$name: the muxer writes no version")
            val encodesVideo = "-c:v libx264" in pairs || "-c:v mjpeg" in pairs
            assertEquals(encodesVideo, "-flags:v +bitexact" in pairs, "$name: a video encoder writes no version")
            assertEquals("-c:a aac" in pairs, "-flags:a +bitexact" in pairs, "$name: the audio encoder writes no version")
            assertEquals("-c:v libx264" in pairs, "-bsf:v filter_units=remove_types=6" in pairs, "$name: an H.264 copy drops x264's SEI")
        }
    }

    /** A stand-in ffmpeg that prints these -encoders, -decoders and -bsfs lists, and version for -version. */
    private fun fakeFfmpeg(
        folder: String,
        encoders: List<String>,
        decoders: List<String>,
        version: String = "ffmpeg version test",
        filters: List<String> = listOf("filter_units"),
    ): Path {
        val bin = Files.createDirectories(dir.resolve(folder))
        fun lines(names: List<String>) = names.joinToString("") { "echo ' V....D $it  (codec x)'\n" }
        val script = "#!/bin/sh\ncase \"\$2\" in\n" +
            "-encoders)\necho ' V..... = Video'\necho ' ------'\n${lines(encoders)};;\n" +
            "-decoders)\necho ' V..... = Video'\necho ' ------'\n${lines(decoders)};;\n" +
            "-bsfs)\necho 'Bitstream filters:'\n${filters.joinToString("") { "echo '$it'\n" }};;\n" +
            "*) echo '$version';;\nesac\n"
        return Files.writeString(bin.resolve("ffmpeg"), script).also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwxr-xr-x")) }
    }

    @Test
    fun `finding ffmpeg - FFMPEG_PATH alone when set, else PATH, and it must run and have the codecs`() {
        val encoders = listOf("libx264", "aac", "mjpeg")
        val decoders = listOf("h264", "hevc", "mjpeg")
        val good = fakeFfmpeg("bin", encoders, decoders)
        val bin = good.parent
        assertEquals(good, FfmpegSetup.find(null, "relative/dir${java.io.File.pathSeparator}$bin"))
        assertNull(FfmpegSetup.find(bin.resolve("missing").toString(), bin.toString()))
        val found = FfmpegSetup.detect(null, bin.toString(), dir).transcoder
        assertTrue(found.ready)
        assertFalse(FfmpegSetup.detect(null, "", dir).transcoder.ready)

        val weak = FfmpegSetup.detect(fakeFfmpeg("weak", listOf("aac"), decoders).toString(), null, dir)
        assertFalse(weak.transcoder.ready)
        assertContains(weak.note, "libx264 encoder")
        val noHevc = FfmpegSetup.detect(fakeFfmpeg("no-hevc", encoders, listOf("h264", "mjpeg", "hevc_cuvid")).toString(), null, dir)
        assertFalse(noHevc.transcoder.ready, "HEIC photos and iPhone videos need the hevc decoder")
        assertContains(noHevc.note, "hevc decoder")
        val described = FfmpegSetup.detect(fakeFfmpeg("described", encoders, listOf("hevc", "mjpeg", "h264_cuvid (codec h264)")).toString(), null, dir)
        assertFalse(described.transcoder.ready, "h264 only in a description doesn't count")
        val noFilter = FfmpegSetup.detect(fakeFfmpeg("no-filter", encoders, decoders, filters = listOf("h264_metadata")).toString(), null, dir)
        assertFalse(noFilter.transcoder.ready, "H.264 copies drop x264's version with filter_units")
        assertContains(noFilter.note, "filter_units bitstream filter")

        val again = FfmpegSetup.detect(fakeFfmpeg("same", encoders, decoders).toString(), null, dir).transcoder
        val other = FfmpegSetup.detect(fakeFfmpeg("other", encoders, decoders, version = "ffmpeg version other").toString(), null, dir).transcoder
        assertEquals(found.fingerprint, again.fingerprint)
        assertTrue(found.fingerprint != other.fingerprint, "another ffmpeg, another fingerprint")
        assertFalse("test" in found.fingerprint.orEmpty(), "a hash, not ffmpeg's own words")

        val plain = Files.writeString(bin.resolve("not-executable"), "")
        assertNull(FfmpegSetup.find(plain.toString(), null))
    }

    @Test
    fun `the start-up note says when this ffmpeg is too old for tiled HEIC photos`() {
        fun setup(version: String) = FfmpegSetup.detect(
            fakeFfmpeg("v-${version.hashCode()}", listOf("libx264", "aac", "mjpeg"), listOf("h264", "hevc", "mjpeg"), version).toString(),
            null,
            dir,
        )
        for (new in listOf("ffmpeg version 8.1 Copyright", "ffmpeg version 9.1", "ffmpeg version 10.0", "ffmpeg version n8.1-7-gabc123")) {
            val found = setup(new)
            assertEquals("ffmpeg found; playable copies are on.", found.note, new)
            assertEquals(true, FfmpegSetup.readsTiledHeic(new), new)
        }
        for (old in listOf("ffmpeg version 8.0.1", "ffmpeg version 7.0.2-static", "ffmpeg version 6.1.1-3ubuntu5")) {
            val found = setup(old)
            assertContains(found.note, "older than 8.1", message = old)
            assertEquals(false, FfmpegSetup.readsTiledHeic(old), old)
        }
        val unknown = setup("ffmpeg version N-118000-gabc123")
        assertContains(unknown.note, "need ffmpeg 8.1 or later")
        assertNull(FfmpegSetup.readsTiledHeic("ffmpeg version N-118000-gabc123"))
    }

    @Test
    fun `ranges, rendition names and Content-Disposition`() {
        assertEquals(RangeRequest.Part(ByteRange(0, 0)), Ranges.parse("bytes=0-0", 10))
        assertEquals(RangeRequest.Part(ByteRange(5, 9)), Ranges.parse("bytes=5-100", 10))
        assertEquals(RangeRequest.Part(ByteRange(7, 9)), Ranges.parse("bytes=-3", 10))
        assertEquals(RangeRequest.Part(ByteRange(0, 9)), Ranges.parse("bytes=-30", 10))
        assertEquals(RangeRequest.Unsatisfiable, Ranges.parse("bytes=10-", 10))
        assertEquals(RangeRequest.Unsatisfiable, Ranges.parse("bytes=-0", 10))
        for (whole in listOf("bytes=5-2", "bytes=0-1,3-4", "items=0-1", "bytes=99999999999999999999-", null)) {
            assertEquals(RangeRequest.Whole, Ranges.parse(whole, 10), whole.toString())
        }

        assertEquals("IMG_1.jpg", RenditionNames.of("IMG_1.HEIC", RenditionName.DISPLAY, "image/jpeg"))
        assertEquals("clip-poster.jpg", RenditionNames.of("clip.mov", RenditionName.POSTER, "image/jpeg"))
        assertEquals("noext.mp4", RenditionNames.of("noext", RenditionName.DISPLAY, "video/mp4"))
        assertEquals("a.pdf", RenditionNames.of("a.pdf", RenditionName.ORIGINAL, "application/pdf"))
        assertEquals("IMG_1.JPG", RenditionNames.of("IMG_1.JPG", RenditionName.ORIGINAL, "image/jpeg"))
        assertEquals("IMG_2.heif", RenditionNames.of("IMG_2.heif", RenditionName.ORIGINAL, "image/heic"))
        assertEquals("voice.mp4", RenditionNames.of("voice.mp4", RenditionName.ORIGINAL, "audio/mp4"))
        assertEquals("invoice.exe.mp3", RenditionNames.of("invoice.exe", RenditionName.ORIGINAL, "audio/mpeg"))
        assertEquals("page.html.pdf", RenditionNames.of("page.html", RenditionName.ORIGINAL, "application/pdf"))
        assertEquals("noext.png", RenditionNames.of("noext", RenditionName.ORIGINAL, "image/png"))

        assertEquals("inline; filename=\"a b.pdf\"; filename*=UTF-8''a%20b.pdf", ContentDisposition.of("inline", "a b.pdf"))
        assertEquals(
            "attachment; filename=\"x__Set-Cookie: y.pdf\"; filename*=UTF-8''x__Set-Cookie%3A%20y.pdf",
            ContentDisposition.of("attachment", "x\r\nSet-Cookie: y.pdf"),
        )
        assertEquals("inline; filename=\"it's (1)*.jpg\"; filename*=UTF-8''it%27s%20%281%29%2A.jpg", ContentDisposition.of("inline", "it's (1)*.jpg"))
        assertEquals("inline; filename=\"file\"; filename*=UTF-8''file", ContentDisposition.of("inline", "  "))
    }

    @Test
    fun `paths - ids are checked, and nothing leaves the data dir`() {
        val root = dir.resolve("store")
        val paths = StorePaths(root)
        assertEquals(UploadIds.parse("0F8FAD5B-D9CB-469F-A165-70867728950E"), "0f8fad5b-d9cb-469f-a165-70867728950e")
        assertNull(UploadIds.parse("../../etc/passwd"))
        val blobId = "ab".padEnd(32, '0')
        assertEquals(root.resolve("blobs").resolve("ab").resolve(blobId), paths.blobDir(blobId))
        assertEquals(404, assertFailsWith<StoreException> { paths.blobDir("../../etc/passwd") }.status)
        assertEquals(404, assertFailsWith<StoreException> { paths.blobDir("A".repeat(32)) }.status)
        assertEquals(404, assertFailsWith<StoreException> { paths.uploadDir("0F8FAD5B-D9CB-469F-A165-70867728950E") }.status)
        assertEquals(500, assertFailsWith<StoreException> { paths.tmpFile("../x") }.status)
        assertEquals(500, assertFailsWith<StoreException> { paths.tmpFile("0123456789abcdef", "/../x") }.status)
        assertEquals(500, assertFailsWith<StoreException> { paths.trashEntry("x/y") }.status)
    }
}
