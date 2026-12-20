package archive.store

import archive.store.contract.AcceptedMime
import archive.store.contract.DerivativeState
import archive.store.derivatives.CancelToken
import archive.store.derivatives.CancelledException
import archive.store.derivatives.FfmpegSetup
import archive.store.derivatives.PosterOptions
import archive.store.derivatives.Processes
import archive.store.disk.AudioPlan
import archive.store.disk.DisplayPlan
import archive.store.disk.Durable
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.VideoPlan
import archive.store.media.Heif
import archive.store.media.IsoBmff
import archive.store.media.PictureSize
import archive.store.media.Sniffer
import archive.store.testing.Media
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real ffmpeg, found as the store finds it (FFMPEG_PATH, else PATH).
 * Without one these tests skip and say why (FakeTranscoder covers the logic);
 * in CI, which has one, they fail instead.
 */
class FfmpegTest {
    private val dir = Files.createTempDirectory("archive-ffmpeg-test-")
    private val setup = FfmpegSetup.detect(System.getenv("FFMPEG_PATH")?.ifBlank { null }, System.getenv("PATH"), dir)
    private val ffmpeg = FfmpegSetup.find(System.getenv("FFMPEG_PATH")?.ifBlank { null }, System.getenv("PATH"))
    /** A hold big enough for any test copy; ffmpeg would refuse Long.MAX_VALUE as -fs. */
    private val bigHold = 1L shl 40
    private val source = listOf("-f", "lavfi", "-i", "testsrc=duration=2:size=320x240:rate=25", "-f", "lavfi", "-i", "sine=duration=2")

    @AfterTest
    fun cleanup() = Durable.deleteTree(dir)

    private fun needFfmpeg() {
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            assertTrue(setup.transcoder.ready, "CI sets FFMPEG_PATH; ${setup.note}")
        }
        assumeTrue(setup.transcoder.ready, "no usable ffmpeg (${setup.note}); set FFMPEG_PATH or put ffmpeg on PATH to run the real transcode tests")
    }

    /**
     * Makes a test input with ffmpeg itself, without ffmpeg's or x264's version in it, so a version
     * in a copy can only be the store's doing; null when this ffmpeg can't.
     */
    private fun make(name: String, args: List<String>): Path? {
        val output = dir.resolve(name)
        val scrub = listOf("-fflags", "+bitexact", "-flags:v", "+bitexact", "-flags:a", "+bitexact") +
            if ("libx264" in args) listOf("-bsf:v", "filter_units=remove_types=6") else emptyList()
        val command = listOf(ffmpeg.toString(), "-nostdin", "-hide_banner", "-loglevel", "error", "-y") + args + scrub + output.toString()
        val result = Processes.run(command, dir, Duration.ofMinutes(2))
        return output.takeIf { result.exitCode == 0 && Files.isRegularFile(it) }?.also { assertNoVersion(Files.readAllBytes(it), "the input $name") }
    }

    /** ffmpeg's library versions (Lavf, Lavc and a number) and x264's ("x264 - core" and a number) tell which build made a copy. */
    private val versions = Regex("Lavf|Lavc[0-9]|x264 - core")

    private fun assertNoVersion(bytes: ByteArray, what: String) {
        val found = versions.find(String(bytes, Charsets.ISO_8859_1))
        assertNull(found, "$what carries \"${found?.value}\"")
    }

    private fun assertNoVersion(file: Path) = assertNoVersion(Files.readAllBytes(file), file.fileName.toString())

    private fun served(store: TestStore, blobId: String, rendition: String): ByteArray {
        val answer = store.rendition(blobId, rendition, TestGrants.view(blobId))
        assertEquals(200, answer.status, "the $rendition: $answer")
        return answer.body
    }

    private fun topLevelBoxes(file: Path): List<String> = FileChannel.open(file, StandardOpenOption.READ).use { channel ->
        val types = mutableListOf<String>()
        var offset = 0L
        while (offset + 8 <= channel.size()) {
            val header = ByteBuffer.allocate(16)
            channel.read(header, offset)
            var size = header.getInt(0).toLong() and 0xffffffffL
            if (size == 1L) size = header.getLong(8) else if (size == 0L) size = channel.size() - offset
            types += String(header.array(), 4, 4, Charsets.ISO_8859_1)
            offset += size
        }
        types
    }

    @Test
    fun `an HEVC MOV becomes an H264 and AAC MP4 with moov before mdat`() {
        needFfmpeg()
        val input = make("hevc.mov", source + listOf("-c:v", "libx265", "-tag:v", "hvc1", "-c:a", "aac", "-f", "mov"))
        assumeTrue(input != null, "this ffmpeg can't encode HEVC (no libx265), so there is no HEVC input to convert")
        assertEquals(AcceptedMime.QUICKTIME, Sniffer.sniffFile(input!!).mime)
        val output = dir.resolve("hevc-display.mp4")
        setup.transcoder.makeDisplay(input, AcceptedMime.QUICKTIME, output, DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.COPY, OutputFormat.MP4)), bigHold, CancelToken())
        assertEquals(listOf("avc1", "mp4a"), IsoBmff.readMovie(output)?.tracks?.map { it.codec })
        val boxes = topLevelBoxes(output)
        assertTrue(boxes.indexOf("moov") < boxes.indexOf("mdat"), boxes.toString())
        assertNoVersion(output)
    }

    @Test
    fun `an H264 MOV is remuxed, and a video poster is a JPEG`() {
        needFfmpeg()
        val input = assertNotNull(make("h264.mov", source + listOf("-c:v", "libx264", "-c:a", "aac", "-f", "mov")), "ffmpeg made the H.264 input")
        val output = dir.resolve("h264-display.mp4")
        setup.transcoder.makeDisplay(input, AcceptedMime.QUICKTIME, output, DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.COPY, AudioPlan.COPY, OutputFormat.MP4)), bigHold, CancelToken())
        assertEquals(AcceptedMime.MP4, Sniffer.sniffFile(output).mime)
        val poster = dir.resolve("poster.jpg")
        setup.transcoder.makePoster(input, poster, PosterOptions(AcceptedMime.QUICKTIME, 1.0, null), CancelToken())
        assertContentEquals(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), Files.readAllBytes(poster).copyOf(3))
        assertNoVersion(output)
        assertNoVersion(poster)
    }

    @Test
    fun `an ALAC M4A becomes AAC`() {
        needFfmpeg()
        val input = assertNotNull(make("alac.m4a", listOf("-f", "lavfi", "-i", "sine=duration=1", "-c:a", "alac", "-f", "ipod")), "ffmpeg made the ALAC input")
        val output = dir.resolve("alac-display.m4a")
        setup.transcoder.makeDisplay(input, AcceptedMime.M4A, output, DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A)), bigHold, CancelToken())
        assertEquals(listOf("mp4a"), IsoBmff.readMovie(output)?.tracks?.map { it.codec })
        assertNoVersion(output)
    }

    @Test
    fun `ffmpeg stops a copy soon after its hold and exits 0, leaving at least the hold, and takes the largest hold the store passes`() {
        needFfmpeg()
        val clip = listOf("-f", "lavfi", "-i", "testsrc=duration=60:size=640x480:rate=25", "-f", "lavfi", "-i", "sine=duration=60")
        val input = assertNotNull(make("h264-cut.mov", clip + listOf("-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-f", "mov")), "ffmpeg made the H.264 input")
        val plan = DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.AAC, OutputFormat.MP4))
        val whole = dir.resolve("whole.mp4")
        setup.transcoder.makeDisplay(input, AcceptedMime.QUICKTIME, whole, plan, Long.MAX_VALUE, CancelToken())
        val hold = Files.size(whole) / 10
        val cut = dir.resolve("cut.mp4")
        setup.transcoder.makeDisplay(input, AcceptedMime.QUICKTIME, cut, plan, hold, CancelToken())
        assertTrue(Files.size(cut) in hold..<Files.size(whole), "${Files.size(cut)} bytes of ${Files.size(whole)}, hold $hold")
    }

    @Test
    fun `a JPEG poster is scaled and turned by its EXIF orientation`() {
        needFfmpeg()
        val input = assertNotNull(make("photo.jpg", listOf("-f", "lavfi", "-i", "testsrc=size=1200x600", "-frames:v", "1")), "ffmpeg made the JPEG input")
        val poster = dir.resolve("photo-poster.jpg")
        setup.transcoder.makePoster(input, poster, PosterOptions(AcceptedMime.JPEG, null, 6), CancelToken())
        assertEquals(PictureSize(320, 640), PictureSize.ofJpeg(poster), "turned a quarter, then fitted in 640")
        assertNoVersion(poster)
    }

    @Test
    fun `a stopped copy kills ffmpeg at once`() {
        needFfmpeg()
        val cancel = CancelToken()
        val output = dir.resolve("long.mp4")
        val input = assertNotNull(make("long.mov", listOf("-f", "lavfi", "-i", "testsrc=duration=120:size=1280x720:rate=30", "-c:v", "libx264", "-preset", "ultrafast", "-f", "mov")))
        var cancelledAt = 0L
        // Linux names a process by its real file, so a link to ffmpeg (Homebrew, version managers) is followed first.
        val names = setOfNotNull(ffmpeg?.toString(), ffmpeg?.toRealPath()?.toString())
        Thread.ofVirtual().start {
            repeat(1000) {
                if (ProcessHandle.current().descendants().anyMatch { it.info().command().orElse("") in names }) {
                    Thread.sleep(200)
                    cancelledAt = System.nanoTime()
                    cancel.cancel()
                    return@start
                }
                Thread.sleep(5)
            }
        }
        val error = runCatching {
            setup.transcoder.makeDisplay(input, AcceptedMime.QUICKTIME, output, DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.NONE, OutputFormat.MP4)), bigHold, cancel)
        }.exceptionOrNull()
        val stoppedAfter = Duration.ofNanos(System.nanoTime() - cancelledAt)
        assertTrue(error is CancelledException, "the copy didn't finish: $error")
        assertTrue(cancelledAt > 0 && stoppedAfter < Duration.ofSeconds(1), "ffmpeg ended $stoppedAfter after the cancel; a 120 s clip takes several seconds to convert")
    }

    @Test
    fun `through the store - an H264 MOV upload gets its playable MP4 and poster from the real ffmpeg`() {
        needFfmpeg()
        val input = assertNotNull(make("clip.mov", source + listOf("-c:v", "libx264", "-c:a", "aac", "-f", "mov")))
        TestStore.start(TestStore.Options(transcoder = setup.transcoder)).use { store ->
            val info = store.put(Files.readAllBytes(input), AcceptedMime.QUICKTIME)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.READY, done.derivative)
            val display = store.dir.resolve("display.mp4")
            Files.write(display, store.rendition(info.blobId, "display", TestGrants.view(info.blobId)).body)
            assertEquals(AcceptedMime.MP4, Sniffer.sniffFile(display).mime)
            assertNoVersion(display)
            assertNoVersion(served(store, info.blobId, "poster"), "the served poster")
            assertEquals(listOf("tmp"), store.names("").filter { it == "tmp" })
            assertEquals(emptyList(), store.names("tmp"))
        }
    }

    @Test
    fun `a HEIC with no picture in it fails cleanly - the copy is failed, tmp is empty and the store stays up`() {
        needFfmpeg()
        TestStore.start(TestStore.Options(transcoder = setup.transcoder)).use { store ->
            val info = store.put(Media.heicShell(dateTimeOriginal = "2015:12:31 22:00:00"), AcceptedMime.HEIC)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            assertTrue(store.stored(info.blobId).path("failure").asString().startsWith("ffmpeg failed"), "ffmpeg itself ran")
            assertEquals(emptyList(), store.names("tmp"))
            assertEquals(200, store.http.get("/health").status)
        }
    }

    /**
     * Through the store: the JPEG copy is the whole photo, or, only with an ffmpeg older than 8.1, the copy
     * failed because it made one tile. Never a READY tile. CI's ffmpeg is 9.1 (ci.yml), so there it must be whole.
     */
    private fun assertWholePhotoOrFailed(photo: ByteArray, mime: AcceptedMime) {
        val expected = assertNotNull(Heif.photo(Files.write(dir.resolve("photo.heic"), photo)), "the photo's own size")
        val version = Processes.run(listOf(assertNotNull(ffmpeg).toString(), "-version"), dir, Duration.ofSeconds(15)).text
        val mustBeWhole = FfmpegSetup.readsTiledHeic(version) == true || System.getenv("GITHUB_ACTIONS") == "true"
        TestStore.start(TestStore.Options(transcoder = setup.transcoder)).use { store ->
            val info = store.put(photo, mime)
            store.store.idle()
            val done = store.info(info.blobId)
            if (done.derivative == DerivativeState.READY || mustBeWhole) {
                assertEquals(DerivativeState.READY, done.derivative, "ffmpeg 8.1 or later: ${store.stored(info.blobId).path("failure").asString()}")
                val display = Files.write(dir.resolve("display.jpg"), store.rendition(info.blobId, "display", TestGrants.view(info.blobId)).body)
                val made = assertNotNull(PictureSize.ofJpeg(display))
                assertTrue(expected.isWhole(made), "a $made JPEG of a ${expected.size} photo")
                assertNotNull(done.renditions.poster)
                assertNoVersion(display)
                assertNoVersion(served(store, info.blobId, "poster"), "the served poster")
            } else {
                assertEquals(DerivativeState.FAILED, done.derivative)
                assertContains(store.stored(info.blobId).path("failure").asString(), "one tile of a tiled photo")
            }
        }
    }

    @Test
    fun `a tiled HEIC photo - the copy is the whole photo, or failed when an older ffmpeg makes one tile`() {
        needFfmpeg()
        val tiles = listOf("red", "blue").map { color ->
            make("$color.hevc", listOf("-f", "lavfi", "-i", "color=$color:size=64x64", "-frames:v", "1", "-c:v", "libx265", "-pix_fmt", "yuv420p", "-x265-params", "log-level=error", "-f", "hevc"))
        }
        assumeTrue(tiles.all { it != null }, "this ffmpeg can't encode HEVC (no libx265), so there are no tiles to put in a photo")
        val photo = Media.heicGrid(
            width = 128, height = 64, tileWidth = 64, tileHeight = 64, columns = 2, rows = 1,
            tiles = tiles.map { Media.hevcTile(Files.readAllBytes(it!!)) },
        )
        assertWholePhotoOrFailed(photo, AcceptedMime.HEIC)
    }

    @Test
    fun `a real HEIC photo becomes a JPEG of the whole photo, or fails with an older ffmpeg`() {
        needFfmpeg()
        val sample = System.getenv("ARCHIVE_TEST_HEIC")?.ifBlank { null }
        assumeTrue(sample != null, "no HEIC sample here: set ARCHIVE_TEST_HEIC to a photo's path to run it")
        assertWholePhotoOrFailed(Files.readAllBytes(Path.of(sample!!)), AcceptedMime.HEIC)
    }
}
