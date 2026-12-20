package archive.store

import archive.grant.TestClock
import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.DerivativeState
import archive.store.contract.PartialDate
import archive.store.derivatives.PosterOptions
import archive.store.disk.AudioPlan
import archive.store.disk.DisplayPlan
import archive.store.disk.FfmpegPlan
import archive.store.disk.OutputFormat
import archive.store.disk.VideoPlan
import archive.store.media.PictureSize
import archive.store.service.Derivatives
import archive.store.service.DiskSpace
import archive.store.service.Room
import archive.store.testing.FakeTranscoder
import archive.store.testing.Media
import archive.store.testing.Media.Track
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import archive.store.testing.TestStore.Companion.newId
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Playable copies and posters: what gets made, one at a time, and how failures and lack of room are tried again. */
class DerivativesHttpTest {
    private val mib = 1024 * 1024

    private val hevcMov = Media.movie(
        brand = "qt",
        compatible = listOf("qt"),
        tracks = listOf(Track("vide", "hvc1"), Track("soun", "mp4a"), Track("meta", "mebx")),
        apple = mapOf("com.apple.quicktime.creationdate" to "2019-07-04T23:30:00-0700"),
        creation = Instant.parse("2019-07-05T06:30:00Z"),
    )

    private fun hevcMov(mdatBytes: Int) = Media.movie(brand = "qt", compatible = listOf("qt"), tracks = listOf(Track("vide", "hvc1")), mdatBytes = mdatBytes)

    private fun start(options: TestStore.Options = TestStore.Options()) = TestStore.start(options)

    private fun waitFor(what: String, condition: () -> Boolean) {
        repeat(500) {
            if (condition()) {
                return
            }
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for $what")
    }

    @Test
    fun `an HEVC MOV gets an H264 MP4 copy and a poster`() {
        val transcoder = FakeTranscoder()
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            assertEquals(AssetKind.VIDEO, info.kind)
            assertEquals(AcceptedMime.QUICKTIME, info.mime)
            assertEquals(DerivativeState.PENDING, info.derivative)
            assertEquals(PartialDate(2019, 7, 4), info.capturedOn, "the local day as written, not the UTC one")

            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.READY, done.derivative)
            assertEquals("video/mp4", done.renditions.display?.mime)
            assertEquals("image/jpeg", done.renditions.poster?.mime)
            assertEquals(
                FakeTranscoder.Call("display", plan = DisplayPlan.ffmpeg(FfmpegPlan(VideoPlan.H264, AudioPlan.COPY, OutputFormat.MP4)), inputMime = AcceptedMime.QUICKTIME),
                transcoder.calls[0].copy(maxBytes = null),
            )
            assertEquals(PosterOptions(AcceptedMime.QUICKTIME, 1.0, null), transcoder.calls[1].options)

            val token = TestGrants.view(info.blobId, "IMG_0042.MOV")
            val display = store.rendition(info.blobId, "display", token)
            assertEquals(200, display.status)
            assertEquals("video/mp4", display.header("Content-Type"))
            assertContains(display.header("Content-Disposition")!!, "filename=\"IMG_0042.mp4\"")
            assertEquals("fake mp4", display.text)
            val poster = store.rendition(info.blobId, "poster", token)
            assertContains(poster.header("Content-Disposition")!!, "filename=\"IMG_0042-poster.jpg\"")
            assertEquals(emptyList(), store.names("tmp"))
        }
    }

    @Test
    fun `which copies get made - MP4 H264 and AAC none, MOV H264 a remux, M4A ALAC to AAC, M4A AAC none`() {
        val transcoder = FakeTranscoder()
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val mp4 = store.put(Media.movie(creation = Instant.parse("2021-03-04T23:59:00Z")), AcceptedMime.MP4)
            assertEquals(DerivativeState.NOT_NEEDED, mp4.derivative)
            assertEquals(PartialDate(2021, 3, 4), mp4.capturedOn, "mvhd's creation_time, read as UTC")
            val mov = store.put(Media.movie(brand = "qt"), AcceptedMime.QUICKTIME)
            assertEquals(DerivativeState.PENDING, mov.derivative)
            val alac = store.put(Media.movie(brand = "M4A", tracks = listOf(Track("soun", "alac"))), AcceptedMime.M4A)
            assertEquals(AssetKind.AUDIO, alac.kind)
            assertEquals(DerivativeState.PENDING, alac.derivative)
            val aac = store.put(Media.movie(brand = "M4A", tracks = listOf(Track("soun", "mp4a"))), AcceptedMime.M4A)
            assertEquals(DerivativeState.NOT_NEEDED, aac.derivative)

            store.store.idle()
            assertEquals(
                listOf(FfmpegPlan(VideoPlan.COPY, AudioPlan.COPY, OutputFormat.MP4), FfmpegPlan(VideoPlan.NONE, AudioPlan.AAC, OutputFormat.M4A)),
                transcoder.displayCalls().map { it.plan?.ffmpeg },
            )
            assertEquals(
                listOf(mov.size + mov.size / 8, alac.size + alac.size / 8),
                transcoder.displayCalls().map { it.maxBytes },
                "a copy that isn't an H.264 re-encode holds the original's size and an eighth",
            )
            assertEquals(2, transcoder.calls.count { it.kind == "poster" }, "a poster for each video, none for audio")
            assertEquals("image/jpeg", store.info(mp4.blobId).renditions.poster?.mime)
            assertNull(store.info(aac.blobId).renditions.poster)
            assertEquals("audio/mp4", store.info(alac.blobId).renditions.display?.mime)
        }
    }

    @Test
    fun `without ffmpeg the original stays (no-transcoder), and after a restart with ffmpeg the copy gets made`() {
        var store = start()
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            assertEquals(DerivativeState.NO_TRANSCODER, info.derivative)
            assertNull(info.renditions.poster)
            val original = store.rendition(info.blobId, "original", TestGrants.view(info.blobId))
            assertEquals(200, original.status)
            assertEquals("video/quicktime", original.header("Content-Type"))

            store = store.restart { it.copy(transcoder = FakeTranscoder()) }
            store.store.idle()
            val later = store.info(info.blobId)
            assertEquals(DerivativeState.READY, later.derivative)
            assertNotNull(later.renditions.poster)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a failing transcoder marks the copy failed, keeps the original, and keeps the reason off the wire`() {
        start(TestStore.Options(transcoder = FakeTranscoder(fail = true))).use { store ->
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            val response = store.http.get("/blobs/${info.blobId}", store.bearer(TestGrants.view(info.blobId)))
            assertEquals("failed", response.json().path("derivative").asString())
            assertFalse(response.json().has("failure"))
            assertContains(store.stored(info.blobId).path("failure").asString(), "fake transcoder failed")
            assertEquals(200, store.rendition(info.blobId, "original", TestGrants.view(info.blobId)).status)
        }
    }

    @Test
    fun `deleting a blob while its copy is being made stops the job and leaves nothing behind`() {
        val transcoder = FakeTranscoder().apply { gate = CountDownLatch(1) }
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val before = store.store.usedBytes()
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            waitFor("the copy to start") { transcoder.running > 0 }
            assertEquals(204, store.delete(info.blobId).status)
            waitFor("the job to stop") { transcoder.running == 0 }
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(before, store.store.usedBytes())
            assertEquals(emptyList(), store.names("tmp"))
            assertEquals(emptyList(), store.names("blobs/${info.blobId.substring(0, 2)}"))
        }
    }

    @Test
    fun `jobs run one at a time`() {
        val transcoder = FakeTranscoder().apply { gate = CountDownLatch(1) }
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            repeat(3) { store.put(hevcMov, AcceptedMime.QUICKTIME) }
            waitFor("the first copy to start") { transcoder.running > 0 }
            Thread.sleep(30)
            assertEquals(1, transcoder.running)
            assertEquals(3, store.store.queuedJobs)
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(1, transcoder.maxRunning)
            assertEquals(6, transcoder.calls.size)
        }
    }

    @Test
    fun `HEIC - the EXIF day is read, a JPEG copy is made through the transcoder, and the poster comes from it`() {
        val transcoder = FakeTranscoder()
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(Media.heicShell(dateTimeOriginal = "2015:12:31 23:59:59"), AcceptedMime.HEIC)
            assertEquals(AcceptedMime.HEIC, info.mime)
            assertEquals(PartialDate(2015, 12, 31), info.capturedOn)
            assertEquals(DerivativeState.PENDING, info.derivative)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.READY, done.derivative)
            assertEquals("image/jpeg", done.renditions.display?.mime)
            assertEquals(DisplayPlan.HEIC_TO_JPEG, transcoder.calls[0].plan)
            assertEquals(info.size * 3, transcoder.calls[0].maxBytes, "a HEIC's JPEG holds three times the photo")
            assertEquals(PosterOptions(AcceptedMime.JPEG, null, null), transcoder.calls.last().options)
            val display = store.rendition(info.blobId, "display", TestGrants.view(info.blobId, "IMG_7.HEIC"))
            assertEquals("image/jpeg", display.header("Content-Type"))
            assertContains(display.header("Content-Disposition")!!, "filename=\"IMG_7.jpg\"")
        }
    }

    private val tiledPhoto = Media.heicGrid(width = 120, height = 64, tileWidth = 64, tileHeight = 64, columns = 2, rows = 1)

    @Test
    fun `a tiled HEIC whose JPEG is one tile is failed with the reason, never ready, and gets no poster`() {
        val transcoder = FakeTranscoder(heicJpeg = PictureSize(64, 64))
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(tiledPhoto, AcceptedMime.HEIC)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.FAILED, done.derivative)
            assertNull(done.renditions.display)
            assertNull(done.renditions.poster)
            val failure = store.stored(info.blobId).path("failure").asString()
            assertContains(failure, "The JPEG copy is 64x64 but the photo is 120x64")
            assertEquals(emptyList(), store.names("tmp"))
            assertFalse(Files.exists(store.blobDir(info.blobId).resolve("display")))
            assertEquals(0, transcoder.calls.count { it.kind == "poster" })
        }
    }

    @Test
    fun `a tiled HEIC whose JPEG is the whole photo, turned or not, is ready with its poster`() {
        for (made in listOf(PictureSize(120, 64), PictureSize(64, 120))) {
            start(TestStore.Options(transcoder = FakeTranscoder(heicJpeg = made))).use { store ->
                val info = store.put(tiledPhoto, AcceptedMime.HEIC)
                store.store.idle()
                val done = store.info(info.blobId)
                assertEquals(DerivativeState.READY, done.derivative, "a $made JPEG")
                assertNotNull(done.renditions.poster)
            }
        }
    }

    @Test
    fun `HEIC without ffmpeg keeps the original as no playable copy yet, and no poster`() {
        start().use { store ->
            val info = store.put(Media.heicShell(brand = "mif1"), AcceptedMime.HEIF)
            assertEquals(AcceptedMime.HEIF, info.mime)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.NO_TRANSCODER, done.derivative)
            assertNull(done.renditions.poster)
        }
    }

    @Test
    fun `a JPEG poster carries the EXIF orientation to ffmpeg`() {
        val transcoder = FakeTranscoder()
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(Media.jpeg(dateTimeOriginal = "2012:01:02 03:04:05", orientation = 6), AcceptedMime.JPEG)
            assertEquals(DerivativeState.NOT_NEEDED, info.derivative)
            store.store.idle()
            assertEquals(listOf(FakeTranscoder.Call("poster", options = PosterOptions(AcceptedMime.JPEG, null, 6))), transcoder.calls.toList())
        }
    }

    @Test
    fun `a copy that doesn't fit under the quota waits, and is made once a delete frees room`() {
        val bytes = hevcMov(400_000)
        val filler = Media.concat(Media.pdf("filler"), ByteArray((1.2 * mib).toInt()))
        val transcoder = FakeTranscoder()
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 2 + (1.1 * mib).toInt()}"), transcoder = transcoder)).use { store ->
            val kept = store.put(filler, AcceptedMime.PDF)
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            assertTrue(store.stored(info.blobId).path("waitingForRoom").asBoolean())
            assertEquals(0, transcoder.calls.size)

            assertEquals(204, store.delete(kept.blobId).status)
            store.store.idle()
            val later = store.info(info.blobId)
            assertEquals(DerivativeState.READY, later.derivative)
            assertNotNull(later.renditions.poster)
            val stored = store.stored(info.blobId)
            assertFalse(stored.has("waitingForRoom"))
            assertFalse(stored.has("failure"), "no stale reason once nothing failed")
        }
    }

    @Test
    fun `room freed while the waiting blob's own job still runs - its copy is tried again after that job`() {
        val bytes = hevcMov((2.5 * mib).toInt())
        val filler = Media.concat(Media.pdf("filler"), ByteArray((1.2 * mib).toInt()))
        val transcoder = FakeTranscoder()
        val quota = filler.size + bytes.size * 3 - (0.5 * mib).toInt()
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "$quota"), transcoder = transcoder)).use { store ->
            val kept = store.put(filler, AcceptedMime.PDF)
            transcoder.gate = CountDownLatch(1)
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            waitFor("the poster to start") { transcoder.running > 0 }
            assertEquals(listOf("poster"), transcoder.calls.map { it.kind }, "the copy didn't fit; the poster did and is being made")
            assertTrue(store.stored(info.blobId).path("waitingForRoom").asBoolean())
            assertEquals(204, store.delete(kept.blobId).status)
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        }
    }

    @Test
    fun `room freed just after a copy found none - the copy is tried again, not left waiting`() {
        val bytes = hevcMov(400_000)
        val filler = Media.concat(Media.pdf("filler"), ByteArray((1.2 * mib).toInt()))
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 2 + (1.1 * mib).toInt()}"), transcoder = FakeTranscoder())).use { store ->
            val kept = store.put(filler, AcceptedMime.PDF)
            val freed = AtomicBoolean()
            val deleteInTheGap = object : AppenderBase<ILoggingEvent>() {
                override fun append(event: ILoggingEvent) {
                    if (event.formattedMessage.contains("waits for room") && freed.compareAndSet(false, true)) {
                        Thread.ofVirtual().start { assertEquals(204, store.delete(kept.blobId).status) }.join()
                    }
                }
            }
            val logger = LoggerFactory.getLogger(Derivatives::class.java) as Logger
            deleteInTheGap.start()
            logger.addAppender(deleteInTheGap)
            try {
                val info = store.put(bytes, AcceptedMime.QUICKTIME)
                store.store.idle()
                assertTrue(freed.get(), "the delete ran between the room check and the wait")
                assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
            } finally {
                logger.detachAppender(deleteInTheGap)
            }
        }
    }

    @Test
    fun `a copy holds its room while it is made, so an upload can't take it meanwhile`() {
        val bytes = hevcMov(400_000)
        val transcoder = FakeTranscoder()
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 3 + 300_000}"), transcoder = transcoder)).use { store ->
            transcoder.gate = CountDownLatch(1)
            store.put(bytes, AcceptedMime.QUICKTIME)
            waitFor("the copy to start") { transcoder.running > 0 }
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), 500_000, "application/pdf")
            val refused = store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray())
            assertEquals(507, refused.status, "the copy holds twice the HEVC original for its H.264 re-encode")
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(204, store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray()).status, "the finished copy holds only what it wrote")
        }
    }

    @Test
    fun `a copy holds its room on the disk too, past the quota`() {
        var free = 1L shl 40
        val transcoder = FakeTranscoder()
        start(TestStore.Options(transcoder = transcoder, diskSpace = DiskSpace { free })).use { store ->
            transcoder.gate = CountDownLatch(1)
            store.put(hevcMov(200_000), AcceptedMime.QUICKTIME)
            waitFor("the copy to start") { transcoder.running > 0 }
            free = Room.MIN_FREE_DISK_BYTES + 500_000
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), 200_000, "application/pdf")
            assertEquals(507, store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray()).status, "400 kB of the 500 kB free is the copy's")
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(204, store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray()).status)
        }
    }

    @Test
    fun `a copy may write only its hold, and one that reaches it is made again at once holding twice as much`() {
        val bytes = hevcMov(400_000)
        val transcoder = FakeTranscoder(displayBytes = 1_000_000)
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            val hold = bytes.size * 2L
            assertEquals(
                listOf(hold, 2 * (hold + 1)),
                transcoder.displayCalls().map { it.maxBytes },
                "twice the HEVC original, then twice what the first try wrote",
            )
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.READY, done.derivative)
            assertEquals(1_000_000, done.renditions.display?.size)
            val stored = store.stored(info.blobId)
            assertFalse(stored.has("copyRoom"))
            assertFalse(stored.has("waitingForRoom"))
            assertFalse(stored.has("failure"))
            assertFalse(stored.has("attempts"), "reaching the hold isn't a failed run")
            assertEquals(emptyList(), store.names("tmp"))
        }
    }

    @Test
    fun `a finished copy counts toward the quota with the size it came out`() {
        val bytes = hevcMov(400_000)
        val quota = bytes.size * 3L + 100_000
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "$quota"), transcoder = FakeTranscoder(displayBytes = 300_000))).use { store ->
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(300_000, store.info(info.blobId).renditions.display?.size)
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), quota - bytes.size - 300_000 + 1, "application/pdf")
            assertEquals(507, store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray()).status, "the original and the copy leave a byte less than that")
        }
    }

    @Test
    fun `an upload that starts while a copy is made gets only the room past its hold, and the copy can't take that room`() {
        val bytes = hevcMov(200_000)
        val hold = bytes.size * 2L
        var free = 1L shl 40
        val transcoder = FakeTranscoder(displayBytes = 700_000)
        start(TestStore.Options(transcoder = transcoder, diskSpace = DiskSpace { free })).use { store ->
            transcoder.gate = CountDownLatch(1)
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            waitFor("the copy to start") { transcoder.running > 0 }
            free = Room.MIN_FREE_DISK_BYTES + 1_000_000
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), 1_000_000 - hold, "application/pdf")
            assertEquals(204, store.sendChunk(uploadId, token, 0, "%PDF-1.4\n".toByteArray()).status, "the upload fits past the copy's hold")
            transcoder.gate?.countDown()
            store.store.idle()
            assertEquals(listOf(hold), transcoder.displayCalls().map { it.maxBytes }, "its hold, not the room the disk had when it started")
            val waiting = store.stored(info.blobId)
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative, "twice the hold doesn't fit past the upload")
            assertTrue(waiting.path("waitingForRoom").asBoolean())
            assertEquals(2 * (hold + 1), waiting.path("copyRoom").asLong())
            assertContains(waiting.path("failure").asString(), "room", message = "tried at once with twice the room, which isn't there")

            assertEquals(204, store.abort(uploadId, token).status)
            store.store.idle()
            assertEquals(listOf(hold, 2 * (hold + 1)), transcoder.displayCalls().map { it.maxBytes }, "the next try holds the bigger room at once")
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
            assertFalse(store.stored(info.blobId).has("copyRoom"))
        }
    }

    @Test
    fun `a copy that outgrew its hold holds the bigger room at the next start`() {
        val bytes = hevcMov(400_000)
        val hold = bytes.size * 2L
        val quota = bytes.size + hold + 100_000
        var store = start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "$quota"), transcoder = FakeTranscoder(displayBytes = 1_000_000)))
        try {
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(2 * (hold + 1), store.stored(info.blobId).path("copyRoom").asLong())
            val next = FakeTranscoder(displayBytes = 1_000_000)
            store = store.restart { it.copy(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${quota * 10}"), transcoder = next) }
            store.store.idle()
            assertEquals(listOf(2 * (hold + 1)), next.displayCalls().map { it.maxBytes })
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a poster that reaches its hold has failed, once, and isn't made again at once`() {
        val transcoder = FakeTranscoder(posterBytes = mib)
        start(TestStore.Options(transcoder = transcoder)).use { store ->
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.READY, done.derivative)
            assertNull(done.renditions.poster)
            val stored = store.stored(info.blobId)
            assertEquals("failed", stored.path("poster").asString())
            assertEquals(1, stored.path("attempts").asInt())
            assertFalse(stored.has("waitingForRoom"))
            assertFalse(stored.has("copyRoom"))
            assertContains(stored.path("failure").asString(), "A poster reached the 1 MB it held")
            assertEquals(1, transcoder.calls.count { it.kind == "poster" })
            assertEquals(emptyList(), store.names("tmp"))
        }
    }

    @Test
    fun `a copy that waits for room is made once an upload holding room is given up`() {
        val bytes = hevcMov(400_000)
        start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 2 + (1.1 * mib).toInt()}"), transcoder = FakeTranscoder())).use { store ->
            val holdId = newId()
            val hold = TestGrants.upload(holdId, newId(), (1.2 * mib).toLong(), "application/pdf")
            assertEquals(204, store.sendChunk(holdId, hold, 0, "%PDF-1.4\n".toByteArray()).status)
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            assertEquals(204, store.abort(holdId, hold).status)
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        }
    }

    @Test
    fun `a copy that waits for room is made at the next sweep once an upload holding room has gone idle`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        val bytes = hevcMov(400_000)
        val options = TestStore.Options(
            env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 2 + (1.1 * mib).toInt()}"),
            transcoder = FakeTranscoder(),
            clock = clock,
        )
        start(options).use { store ->
            val holdId = newId()
            val hold = TestGrants.upload(holdId, newId(), (1.2 * mib).toLong(), "application/pdf")
            assertEquals(204, store.sendChunk(holdId, hold, 0, "%PDF-1.4\n".toByteArray()).status)
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            clock.advance(Room.UPLOAD_IDLE.toMillis() * 4)
            assertEquals(0, store.store.sweep())
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        }
    }

    @Test
    fun `a copy that didn't fit is made at the next start once the quota allows it`() {
        val bytes = hevcMov(400_000)
        var store = start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size + 100_000}"), transcoder = FakeTranscoder()))
        try {
            val info = store.put(bytes, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            store = store.restart { it.copy(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${bytes.size * 100}")) }
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        } finally {
            store.close()
        }
    }

    @Test
    fun `the disk half of the room check - a copy waits when the disk is short, even under the quota`() {
        var free = 1L shl 40
        start(TestStore.Options(transcoder = FakeTranscoder(), diskSpace = DiskSpace { free })).use { store ->
            val uploadId = store.upload(hevcMov(200_000), AcceptedMime.QUICKTIME)
            free = Room.MIN_FREE_DISK_BYTES + 100_000
            val info = TestStore.blobInfo(store.complete(uploadId))
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            assertContains(store.stored(info.blobId).path("failure").asString(), "room")
        }
    }

    @Test
    fun `the disk half of the room check counts what started uploads still have to write`() {
        var free = 1L shl 40
        start(TestStore.Options(transcoder = FakeTranscoder(), diskSpace = DiskSpace { free })).use { store ->
            val holdId = newId()
            val hold = TestGrants.upload(holdId, newId(), 200_000, "application/pdf")
            assertEquals(204, store.sendChunk(holdId, hold, 0, "%PDF-1.4\n".toByteArray()).status)
            val uploadId = store.upload(hevcMov(150_000), AcceptedMime.QUICKTIME)
            free = Room.MIN_FREE_DISK_BYTES + 300_000
            val info = TestStore.blobInfo(store.complete(uploadId))
            store.store.idle()
            assertEquals(
                DerivativeState.FAILED,
                store.info(info.blobId).derivative,
                "300 kB free past the reserve, but 200 kB of it is promised to the started upload",
            )
            assertContains(store.stored(info.blobId).path("failure").asString(), "room")
        }
    }

    @Test
    fun `a copy that failed for another reason is tried again at the next starts, three runs in all`() {
        val failing = FakeTranscoder(fail = true)
        var store = start(TestStore.Options(transcoder = failing))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(1, store.stored(info.blobId).path("attempts").asInt())
            repeat(2) {
                store = store.restart()
                store.store.idle()
            }
            val stored = store.stored(info.blobId)
            assertEquals("failed", stored.path("derivative").asString())
            assertEquals(3, stored.path("attempts").asInt())
            assertEquals(3, failing.displayCalls().size)
            store = store.restart()
            assertEquals(0, store.store.queuedJobs, "no fourth try")
        } finally {
            store.close()
        }
    }

    @Test
    fun `copies that failed three runs get three more when ffmpeg changes, and none while it stays the same`() {
        val failing = FakeTranscoder(fail = true, fingerprint = "ffmpeg-a")
        var store = start(TestStore.Options(transcoder = failing))
        try {
            val info = store.put(Media.heicShell(), AcceptedMime.HEIC)
            store.store.idle()
            repeat(3) {
                store = store.restart()
                store.store.idle()
            }
            assertEquals(3, failing.displayCalls().size)
            assertEquals(0, store.store.queuedJobs)

            val other = FakeTranscoder(fail = true, fingerprint = "ffmpeg-b")
            store = store.restart { it.copy(transcoder = other) }
            store.store.idle()
            assertEquals(1, other.displayCalls().size, "a new ffmpeg gets a run at once")
            assertEquals(1, store.stored(info.blobId).path("attempts").asInt(), "and the count starts again")
            store = store.restart { it.copy(transcoder = other) }
            store.store.idle()
            assertEquals(2, other.displayCalls().size)

            store = store.restart { it.copy(transcoder = FakeTranscoder(fingerprint = "ffmpeg-c")) }
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
            assertEquals("ffmpeg-c", TestStore.JSON.readTree(Files.readAllBytes(store.dir.resolve("transcoder.json"))).path("fingerprint").asString())
        } finally {
            store.close()
        }
    }

    @Test
    fun `a copy waiting for room is tried again even after three failed runs`() {
        var store = start(TestStore.Options(transcoder = FakeTranscoder()))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            store.stop()
            val stored = store.stored(info.blobId) as ObjectNode
            val renditions = stored.path("renditions") as ObjectNode
            renditions.remove("display")
            renditions.remove("poster")
            stored.put("derivative", "failed").put("poster", "failed").put("attempts", 3).put("waitingForRoom", true)
            Files.write(store.blobDir(info.blobId).resolve("info.json"), TestStore.JSON.writeValueAsBytes(stored))
            Files.delete(store.blobDir(info.blobId).resolve("display"))
            Files.delete(store.blobDir(info.blobId).resolve("poster"))
            store = store.restart()
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a passing failure, then a restart with a working transcoder - the copy and poster get made`() {
        var store = start(TestStore.Options(transcoder = FakeTranscoder(fail = true)))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            assertEquals(DerivativeState.FAILED, store.info(info.blobId).derivative)
            store = store.restart { it.copy(transcoder = FakeTranscoder()) }
            store.store.idle()
            val later = store.info(info.blobId)
            assertEquals(DerivativeState.READY, later.derivative)
            assertNotNull(later.renditions.poster)
        } finally {
            store.close()
        }
    }

    @Test
    fun `stopping the store mid-copy leaves it pending, not failed, and the next start makes it`() {
        val transcoder = FakeTranscoder().apply { gate = CountDownLatch(1) }
        var store = start(TestStore.Options(transcoder = transcoder))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            waitFor("the copy to start") { transcoder.running > 0 }
            store.stop()
            val stored = store.stored(info.blobId)
            assertEquals("pending", stored.path("derivative").asString())
            assertFalse(stored.has("failure"))
            store = store.restart { it.copy(transcoder = FakeTranscoder()) }
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a HEIC whose JPEG copy failed is tried again at start, three runs in all, with no poster job meanwhile`() {
        val transcoder = FakeTranscoder(fail = true)
        var store = start(TestStore.Options(transcoder = transcoder))
        try {
            val info = store.put(Media.heicShell(), AcceptedMime.HEIC)
            store.store.idle()
            val done = store.info(info.blobId)
            assertEquals(DerivativeState.FAILED, done.derivative)
            assertNull(done.renditions.poster)
            repeat(3) {
                store = store.restart()
                store.store.idle()
            }
            assertEquals(3, transcoder.displayCalls().size)
            assertEquals(0, store.store.queuedJobs)
            assertEquals(0, transcoder.calls.count { it.kind == "poster" })
        } finally {
            store.close()
        }
    }
}
