package archive.store

import archive.grant.GrantEnvelope
import archive.grant.TestClock
import archive.grant.UploadGrant
import archive.openapi.OddRequests
import archive.openapi.RequestCheck
import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.DerivativeState
import archive.store.contract.PartialDate
import archive.store.contract.RenditionInfo
import archive.store.disk.Durable
import archive.store.http.StoreException
import archive.store.service.Chunk
import archive.store.service.DiskSpace
import archive.store.service.Room
import archive.store.testing.Media
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import archive.store.testing.TestStore.Companion.newId
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Chunked uploads: offsets, refusals before writing, sniffing, complete, and what a broken chunk leaves. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class UploadsHttpTest {
    private val store = TestStore.start()

    @AfterAll
    fun stop() = store.close()

    private class Started(val uploadId: String, val folderId: String, val token: String)

    private fun start(size: Long, mime: AcceptedMime, uploadId: String = newId(), folderId: String = newId()) =
        Started(uploadId, folderId, TestGrants.upload(uploadId, folderId, size, mime.wire))

    private fun start(bytes: ByteArray, mime: AcceptedMime) = start(bytes.size.toLong(), mime)

    private val pdfStart = "%PDF-1.4\n".toByteArray()

    @Test
    fun `a JPEG uploads in chunks, resumes from HEAD, and complete returns its BlobInfo with the EXIF day`() {
        val bytes = Media.concat(Media.jpeg(dateTimeOriginal = "2010:06:15 23:30:00"), ByteArray(150_000) { 7 })
        val upload = start(bytes, AcceptedMime.JPEG)

        val before = store.head(upload.uploadId, upload.token)
        assertEquals(200, before.status)
        assertEquals("0", before.header("Upload-Offset"))
        assertEquals(bytes.size.toString(), before.header("Upload-Length"))

        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(50_000)).status)
        assertEquals("50000", store.head(upload.uploadId, upload.token).header("Upload-Offset"))
        val rest = store.sendChunk(upload.uploadId, upload.token, 50_000, bytes.copyOfRange(50_000, bytes.size))
        assertEquals(204, rest.status)
        assertEquals(bytes.size.toString(), rest.header("Upload-Offset"))

        val info = TestStore.blobInfo(store.complete(upload.uploadId))
        assertEquals(AssetKind.IMAGE, info.kind)
        assertEquals(AcceptedMime.JPEG, info.mime)
        assertEquals(bytes.size.toLong(), info.size)
        assertEquals(PartialDate(2010, 6, 15), info.capturedOn)
        assertEquals(DerivativeState.NOT_NEEDED, info.derivative)
        assertEquals(RenditionInfo("image/jpeg", bytes.size.toLong()), info.renditions.original)

        assertEquals(info.blobId, TestStore.blobInfo(store.complete(upload.uploadId)).blobId, "a retried complete returns the same blob")
        assertTrue(Files.isDirectory(store.blobDir(info.blobId)))
        assertEquals(listOf("upload.json"), store.names("uploads/${upload.uploadId}"))
    }

    @Test
    fun `a chunk at the wrong offset is 409 with the real offset, and nothing is written`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(100)).status)
        val wrong = store.sendChunk(upload.uploadId, upload.token, 300, bytes.copyOfRange(300, bytes.size))
        assertEquals(409, wrong.status)
        assertEquals("100", wrong.header("Upload-Offset"))
        assertEquals("conflict", wrong.errorCode())

        val fresh = start(bytes, AcceptedMime.PDF)
        val notFromZero = store.sendChunk(fresh.uploadId, fresh.token, 10, bytes.copyOfRange(10, bytes.size))
        assertEquals(409, notFromZero.status)
        assertEquals("0", notFromZero.header("Upload-Offset"))
    }

    @Test
    fun `bytes past the declared size, a wrong Content-Type and an oversized chunk are refused`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.PDF)
        val tooLong = store.sendChunk(upload.uploadId, upload.token, 0, Media.concat(bytes, "extra".toByteArray()))
        assertEquals(400, tooLong.status)
        assertEquals("0", store.head(upload.uploadId, upload.token).header("Upload-Offset"))

        val wrongType = store.http.send(
            "PATCH", "/uploads/${upload.uploadId}", bytes, "text/plain", store.bearer(upload.token) + ("Upload-Offset" to "0"),
            RequestCheck.INVALID,
        )
        assertEquals(400, wrongType.status)

        Socket(InetAddress.getLoopbackAddress(), store.port).use { socket ->
            socket.soTimeout = 10_000
            val request = "PATCH /uploads/${upload.uploadId} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${upload.token}\r\n" +
                "Content-Type: application/offset+octet-stream\r\nUpload-Offset: 0\r\nContent-Length: ${64 * 1024 * 1024 + 1}\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray())
            val head = readHead(socket)
            assertTrue(head.startsWith("HTTP/1.1 413"), "refused from the headers, before the body is read: $head")
            assertTrue(Regex("(?i)\r\nconnection: close\r\n").containsMatchIn(head), head)
        }
    }

    /** The status line and headers of the answer on a raw socket. */
    private fun readHead(socket: Socket): String {
        val input = socket.getInputStream()
        val text = StringBuilder()
        while (!text.endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) {
                break
            }
            text.append(byte.toChar())
        }
        return text.toString()
    }

    @Test
    fun `no grant, a grant for another action or upload, or an expired one - 401 and nothing written`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.PDF)
        val bare = store.http.send("PATCH", "/uploads/${upload.uploadId}", bytes, TestStore.CHUNK, mapOf("Upload-Offset" to "0"))
        assertEquals(401, bare.status)
        assertEquals("grant_refused", bare.errorCode())

        assertEquals(401, store.sendChunk(upload.uploadId, TestGrants.view("a".repeat(32), "x.pdf"), 0, bytes).status)
        assertEquals(401, store.sendChunk(upload.uploadId, start(bytes, AcceptedMime.PDF).token, 0, bytes).status)
        val expired = TestGrants.upload(upload.uploadId, upload.folderId, bytes.size.toLong(), "application/pdf", expiresIn = -5)
        assertEquals(401, store.sendChunk(upload.uploadId, expired, 0, bytes).status)

        assertEquals("0", store.head(upload.uploadId, upload.token).header("Upload-Offset"))
        assertFalse(upload.uploadId in store.names("uploads"))
    }

    @Test
    fun `the per-file cap and the quota refuse before a byte is written`() {
        TestStore.start(TestStore.Options(env = mapOf("ARCHIVE_STORE_MAX_FILE_BYTES" to "600000", "ARCHIVE_STORE_QUOTA_BYTES" to "1000000"))).use { small ->
            val big = start(600_001, AcceptedMime.PDF)
            assertEquals("0", small.head(big.uploadId, big.token).header("Upload-Offset"), "nothing yet; the first chunk is refused")
            val capped = small.sendChunk(big.uploadId, big.token, 0, pdfStart)
            assertEquals(413, capped.status)
            assertEquals("payload_too_large", capped.errorCode())
            assertEquals("This file is 586 KB; the limit is 586 KB per file.", capped.json().path("error").path("message").asString())

            val first = start(600_000, AcceptedMime.PDF)
            assertEquals(204, small.sendChunk(first.uploadId, first.token, 0, Media.pdf()).status)
            assertEquals(600_000, small.store.usedBytes(), "a started upload holds room for its declared size")

            val second = start(400_001, AcceptedMime.PDF)
            val refused = small.sendChunk(second.uploadId, second.token, 0, pdfStart)
            assertEquals(507, refused.status)
            assertEquals("quota_exceeded", refused.errorCode())
            assertFalse(second.uploadId in small.names("uploads"))

            val exact = start(400_000, AcceptedMime.PDF)
            assertEquals(204, small.sendChunk(exact.uploadId, exact.token, 0, pdfStart).status, "exactly the room left fits")
            assertEquals(204, small.abort(exact.uploadId, exact.token).status)

            assertEquals(204, small.abort(first.uploadId, first.token).status)
            assertEquals(0, small.store.usedBytes(), "aborting gives the room back")
            assertFalse(first.uploadId in small.names("uploads"))
        }
    }

    @Test
    fun `an upload left idle holds only what it wrote, and needs room for the rest to carry on`() {
        val mib = 1024 * 1024
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        TestStore.start(TestStore.Options(clock = clock, env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${64 * mib}"))).use { idle ->
            val written = Media.concat(pdfStart, ByteArray(12 * mib - pdfStart.size))
            val cutOff = start(40_000_000, AcceptedMime.PDF)
            assertEquals(204, idle.sendChunk(cutOff.uploadId, cutOff.token, 0, written).status)
            val again = start(40_000_000, AcceptedMime.PDF)
            val refused = idle.sendChunk(again.uploadId, again.token, 0, pdfStart)
            assertEquals(507, refused.status)
            assertEquals(
                "The archive doesn't have room for this file right now.",
                refused.json().path("error").path("message").asString(),
                "no figures: the quota and what is stored stay private",
            )

            clock.advance(Room.UPLOAD_IDLE.toMillis() - 1000)
            assertEquals(40_000_000, idle.store.usedBytes(), "still within the idle window")
            clock.advance(1000)
            assertEquals(written.size.toLong(), idle.store.usedBytes(), "idle: only the bytes it wrote")
            assertEquals(204, idle.sendChunk(again.uploadId, again.token, 0, pdfStart).status)
            assertEquals(written.size + 40_000_000L, idle.store.usedBytes())

            val resumed = idle.sendChunk(cutOff.uploadId, cutOff.token, written.size.toLong(), ByteArray(1000))
            assertEquals(507, resumed.status, "the rest no longer fits")
            assertEquals(
                "The archive doesn't have room for the rest of this file right now.",
                resumed.json().path("error").path("message").asString(),
            )
            assertEquals(written.size.toString(), idle.head(cutOff.uploadId, cutOff.token).header("Upload-Offset"), "its bytes are kept")

            assertEquals(204, idle.abort(again.uploadId, again.token).status)
            assertEquals(204, idle.sendChunk(cutOff.uploadId, cutOff.token, written.size.toLong(), ByteArray(1000)).status)
            assertEquals(40_000_000, idle.store.usedBytes(), "carrying on holds the whole file again")
        }
    }

    @Test
    fun `a full disk refuses an upload the quota would allow`() {
        TestStore.start(TestStore.Options(diskSpace = DiskSpace { 300L * 1024 * 1024 })).use { tight ->
            val upload = start(50L * 1024 * 1024, AcceptedMime.PDF)
            val refused = tight.sendChunk(upload.uploadId, upload.token, 0, pdfStart)
            assertEquals(507, refused.status)
            assertEquals(
                "The archive doesn't have room for this file right now.",
                refused.json().path("error").path("message").asString(),
                "the quota's sentence too, so it doesn't tell which is short",
            )
        }
    }

    @Test
    fun `HTML, SVG, a ZIP, a script and an executable are refused at the first chunk, and stay refused`() {
        for ((bytes, mime) in listOf(
            Media.HTML to AcceptedMime.PDF,
            Media.SVG to AcceptedMime.PNG,
            Media.ZIP to AcceptedMime.PDF,
            Media.SCRIPT to AcceptedMime.JPEG,
            Media.ELF to AcceptedMime.MP4,
        )) {
            val upload = start(bytes, mime)
            val response = store.sendChunk(upload.uploadId, upload.token, 0, bytes)
            assertEquals(415, response.status, mime.wire)
            assertEquals("unsupported_type", response.errorCode())
            assertEquals("This type of file isn't accepted.", response.json().path("error").path("message").asString())
            assertEquals(listOf("upload.json"), store.names("uploads/${upload.uploadId}"), "its bytes are gone")
            assertEquals(409, store.head(upload.uploadId, upload.token).status, "it can't be resumed")
            assertEquals(415, store.sendChunk(upload.uploadId, upload.token, 0, bytes).status)
            assertEquals(415, store.complete(upload.uploadId).status)
        }
    }

    @Test
    fun `a file of another kind than declared is refused (a PDF sent as a photo)`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.JPEG)
        val response = store.sendChunk(upload.uploadId, upload.token, 0, bytes)
        assertEquals(415, response.status)
        assertEquals("This file is a PDF, but it was sent as an image.", response.json().path("error").path("message").asString())
    }

    @Test
    fun `in the MP4 family the tracks decide - an audio-only mp4 sent as video is audio, and the reverse`() {
        val voice = Media.movie(tracks = listOf(Media.Track("soun", "mp4a")))
        val audio = TestStore.blobInfo(store.complete(store.upload(voice, AcceptedMime.MP4)))
        assertEquals(AssetKind.AUDIO to AcceptedMime.M4A, audio.kind to audio.mime)

        val clip = Media.movie(moovLast = true, mdatBytes = 20_000)
        val video = TestStore.blobInfo(store.complete(store.upload(clip, AcceptedMime.M4A)))
        assertEquals(AssetKind.VIDEO to AcceptedMime.MP4, video.kind to video.mime)
    }

    @Test
    fun `outside the MP4 family the declared kind still has to match (ADTS AAC sent as video)`() {
        val bytes = Media.adts(800)
        val upload = start(bytes, AcceptedMime.MP4)
        val response = store.sendChunk(upload.uploadId, upload.token, 0, bytes)
        assertEquals(415, response.status)
        assertEquals("This file is audio, but it was sent as a video.", response.json().path("error").path("message").asString())
    }

    @Test
    fun `an MP4 sent as a photo passes the first look and is refused at complete, as is a movie header with an empty mvhd`() {
        val upload = store.upload(Media.movie(), AcceptedMime.JPEG)
        val refused = store.complete(upload)
        assertEquals(415, refused.status)
        assertEquals("This file is a video, but it was sent as an image.", refused.json().path("error").path("message").asString())
        assertEquals(415, store.complete(upload).status, "and stays refused")

        val emptyMvhd = Media.concat(Media.box("ftyp", "isom".toByteArray(), ByteArray(4)), Media.box("moov", Media.box("mvhd")), Media.box("mdat", ByteArray(64)))
        val broken = store.complete(store.upload(emptyMvhd, AcceptedMime.MP4))
        assertEquals(415, broken.status, broken.toString())
        assertEquals("This file has no video or audio track.", broken.json().path("error").path("message").asString())
    }

    @Test
    fun `a movie whose mvhd time is past the year 9999 completes without a date, and nothing is logged`(output: CapturedOutput) {
        val from = output.all.length
        val bytes = Media.movie(creation = Instant.MAX.minusSeconds(1000), mvhdVersion = 1)
        val done = store.complete(store.upload(bytes, AcceptedMime.MP4))
        assertEquals(200, done.status, done.toString())
        assertTrue(done.json().path("capturedOn").isNull, done.text)
        assertEquals(emptyList(), OddRequests.warnings(output.all.substring(from)))
    }

    @Test
    fun `an MP3 whose ID3 tag (cover art) runs past the first look is taken in one chunk, as in two`() {
        val song = Media.mp3(frames = 400, id3 = true, id3PadBytes = 70_000)
        for (chunkBytes in listOf(song.size, 8192)) {
            val response = store.complete(store.upload(song, AcceptedMime.MP3, chunkBytes = chunkBytes))
            assertEquals(200, response.status, "chunks of $chunkBytes: $response")
            assertEquals(AcceptedMime.MP3, TestStore.blobInfo(response).mime)
        }
    }

    @Test
    fun `a PNG sent as a JPEG is taken as the PNG it is`() {
        val info = TestStore.blobInfo(store.complete(store.upload(Media.png(), AcceptedMime.JPEG)))
        assertEquals(AcceptedMime.PNG, info.mime)
        assertEquals(null, info.capturedOn)
    }

    @Test
    fun `complete before every byte arrived is 409, an unknown upload 404, and a grant for another upload 401`() {
        val bytes = Media.mp3()
        val upload = start(bytes, AcceptedMime.MP3)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(4200)).status)
        assertEquals(409, store.complete(upload.uploadId).status)
        assertEquals(404, store.complete(newId()).status)
        val wrongGrant = store.http.post("/uploads/${upload.uploadId}/complete", headers = store.bearer(TestGrants.complete(newId())))
        assertEquals(401, wrongGrant.status)
    }

    @Test
    fun `a malformed upload id is 404 before any grant check or file call`() {
        for (id in listOf("not-a-uuid", "00000000-0000-0000-0000-00000000000g", "0000000000000000000000000000000000")) {
            val response = store.http.send("PATCH", "/uploads/$id", ByteArray(1), TestStore.CHUNK, mapOf("Upload-Offset" to "0"), RequestCheck.INVALID)
            assertEquals(404, response.status, id)
        }
    }

    @Test
    fun `a finished upload's grant can't abort it, send more, or move its offset`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes).status)
        assertEquals(200, store.complete(upload.uploadId).status)
        assertEquals(409, store.abort(upload.uploadId, upload.token).status)
        assertEquals(409, store.sendChunk(upload.uploadId, upload.token, bytes.size.toLong(), "x".toByteArray()).status)
        assertEquals(bytes.size.toString(), store.head(upload.uploadId, upload.token).header("Upload-Offset"))
    }

    @Test
    fun `a renewed grant with another size, type or folder doesn't match the upload already started`() {
        val bytes = Media.pdf()
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(200)).status)
        val others = listOf(
            TestGrants.upload(upload.uploadId, upload.folderId, bytes.size + 1L, "application/pdf"),
            TestGrants.upload(upload.uploadId, upload.folderId, bytes.size.toLong(), "image/jpeg"),
            TestGrants.upload(upload.uploadId, newId(), bytes.size.toLong(), "application/pdf"),
        )
        for (other in others) {
            assertEquals(409, store.sendChunk(upload.uploadId, other, 200, bytes.copyOfRange(200, bytes.size)).status)
            assertEquals(409, store.head(upload.uploadId, other).status)
        }
        val same = TestGrants.upload(upload.uploadId, upload.folderId, bytes.size.toLong(), "application/pdf")
        assertEquals(204, store.sendChunk(upload.uploadId, same, 200, bytes.copyOfRange(200, bytes.size)).status)
    }

    @Test
    fun `a refused upload gives back the room it held`() {
        val before = store.store.usedBytes()
        val bytes = Media.concat(Media.ZIP, ByteArray(10_000))
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(415, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(5000)).status)
        assertEquals(before, store.store.usedBytes())
    }

    @Test
    fun `bytes no accepted type starts with are refused at the first chunk, long before the whole file`() {
        val upload = start(3L * 1024 * 1024, AcceptedMime.PDF)
        val response = store.sendChunk(upload.uploadId, upload.token, 0, ByteArray(256 * 1024) { 0x41 })
        assertEquals(415, response.status)
    }

    @Test
    fun `two uploads racing for the last room - one gets it, the other is refused`() {
        val slowDisk = DiskSpace {
            Thread.sleep(100)
            1L shl 40
        }
        TestStore.start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "1000000"), diskSpace = slowDisk)).use { slow ->
            val pool = Executors.newFixedThreadPool(2)
            try {
                val statuses = List(2) { start(600_000, AcceptedMime.PDF) }
                    .map { upload -> pool.submit(Callable { slow.sendChunk(upload.uploadId, upload.token, 0, pdfStart).status }) }
                    .map { it.get() }
                assertEquals(listOf(204, 507), statuses.sorted())
            } finally {
                pool.shutdown()
            }
        }
    }

    @Test
    fun `the disk check counts what other uploads still have to write`() {
        val mib = 1024L * 1024
        TestStore.start(TestStore.Options(diskSpace = DiskSpace { Room.MIN_FREE_DISK_BYTES + 150 * mib })).use { disk ->
            val statuses = List(2) { start(100 * mib, AcceptedMime.PDF) }.map { disk.sendChunk(it.uploadId, it.token, 0, pdfStart).status }
            assertEquals(listOf(204, 507), statuses)
        }
    }

    @Test
    fun `a full disk while writing a chunk is 507`() {
        val bytes = Media.concat(Media.pdf(), ByteArray(20_000))
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(10_000)).status)
        val data = store.dir.resolve("uploads/${upload.uploadId}/data")
        Files.delete(data)
        Files.createSymbolicLink(data, java.nio.file.Path.of("/dev/full"))
        val full = store.sendChunk(upload.uploadId, upload.token, 10_000, bytes.copyOfRange(10_000, bytes.size))
        assertEquals(507, full.status)
        assertEquals("quota_exceeded", full.errorCode())
    }

    @Test
    fun `a disk fault while writing a chunk is logged and answered 503, not blamed on the browser`(output: CapturedOutput) {
        val bytes = Media.concat(Media.pdf(), ByteArray(20_000))
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(10_000)).status)
        val data = store.dir.resolve("uploads/${upload.uploadId}/data")
        Files.delete(data)
        Files.createSymbolicLink(data, Files.createDirectories(store.dir.resolve("tmp/not-a-file")))
        val response = store.sendChunk(upload.uploadId, upload.token, 10_000, bytes.copyOfRange(10_000, bytes.size))
        assertEquals(503, response.status)
        assertEquals("store_unavailable", response.errorCode())
        assertTrue("Writing an upload chunk failed." in output.out, "the reason is in the store's log")
        assertEquals("10000", store.head(upload.uploadId, upload.token).header("Upload-Offset"))
    }

    @Test
    fun `a write that fails once the disk is down to its last free bytes is 507, whatever the error says`() {
        var free = 1L shl 40
        TestStore.start(TestStore.Options(diskSpace = DiskSpace { free })).use { disk ->
            val bytes = Media.concat(Media.pdf(), ByteArray(20_000))
            val upload = start(bytes, AcceptedMime.PDF)
            assertEquals(204, disk.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(10_000)).status)
            val data = disk.dir.resolve("uploads/${upload.uploadId}/data")
            Files.delete(data)
            Files.createSymbolicLink(data, Files.createDirectories(disk.dir.resolve("tmp/not-a-file")))
            free = Room.MIN_FREE_DISK_BYTES - 1
            val full = disk.sendChunk(upload.uploadId, upload.token, 10_000, bytes.copyOfRange(10_000, bytes.size))
            assertEquals(507, full.status, full.toString())
            assertEquals("quota_exceeded", full.errorCode())
        }
    }

    @Test
    fun `a chunk that stops arriving is cut off after the idle time, the bytes that came are kept, and nothing is logged`(output: CapturedOutput) {
        TestStore.start(TestStore.Options(env = mapOf("server.tomcat.connection-timeout" to "300ms"))).use { idle ->
            val bytes = Media.concat(Media.pdf(), ByteArray(100_000))
            val upload = start(bytes, AcceptedMime.PDF)
            val from = output.all.length
            Socket(InetAddress.getLoopbackAddress(), idle.port).use { socket ->
                socket.soTimeout = 10_000
                sendHalf(socket, upload, bytes)
                val answer = socket.getInputStream().readAllBytes().decodeToString()
                assertTrue(Regex("^HTTP/1\\.1 40[08] ").containsMatchIn(answer) && "\"invalid_request\"" in answer, answer)
            }
            assertEquals("50000", idle.head(upload.uploadId, upload.token).header("Upload-Offset"))
            assertEquals(204, idle.sendChunk(upload.uploadId, upload.token, 50_000, bytes.copyOfRange(50_000, bytes.size)).status)
            assertEquals(emptyList(), OddRequests.warnings(output.all.substring(from)))
        }
    }

    @Test
    fun `a chunk cut short or reset partway keeps the bytes that came, and nothing is logged`(output: CapturedOutput) {
        for (reset in listOf(false, true)) {
            val bytes = Media.concat(Media.pdf("cut"), ByteArray(100_000))
            val upload = start(bytes, AcceptedMime.PDF)
            val from = output.all.length
            Socket(InetAddress.getLoopbackAddress(), store.port).use { socket ->
                socket.soTimeout = 10_000
                sendHalf(socket, upload, bytes)
                val data = store.dir.resolve("uploads/${upload.uploadId}/data")
                val deadline = System.nanoTime() + 5_000_000_000
                while ((Durable.sizeOf(data) ?: 0) < 50_000 && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (reset) {
                    socket.setSoLinger(true, 0)
                } else {
                    socket.shutdownOutput()
                    val answer = socket.getInputStream().readAllBytes().decodeToString()
                    assertTrue(Regex("^HTTP/1\\.1 40[08] ").containsMatchIn(answer) && "\"invalid_request\"" in answer, answer)
                }
            }
            var offset: String? = null
            repeat(100) {
                if (offset != "50000") {
                    Thread.sleep(20)
                    offset = store.head(upload.uploadId, upload.token).header("Upload-Offset")
                }
            }
            assertEquals("50000", offset, "reset: $reset")
            if (reset) {
                // No answer to wait for: give the store time to log, if it would.
                Thread.sleep(500)
            }
            assertEquals(emptyList(), OddRequests.warnings(output.all.substring(from)), "reset: $reset")
            assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 50_000, bytes.copyOfRange(50_000, bytes.size)).status)
        }
    }

    /** Starts a chunk of every byte, and sends the first 50,000. */
    private fun sendHalf(socket: Socket, upload: Started, bytes: ByteArray) {
        val request = "PATCH /uploads/${upload.uploadId} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${upload.token}\r\n" +
            "Content-Type: application/offset+octet-stream\r\nUpload-Offset: 0\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        socket.getOutputStream().write(request.toByteArray())
        socket.getOutputStream().write(bytes, 0, 50_000)
        socket.getOutputStream().flush()
    }

    @Test
    fun `a slow chunk that keeps arriving is never cut off, however long it takes in all`() {
        TestStore.start(TestStore.Options(env = mapOf("server.tomcat.connection-timeout" to "150ms"))).use { idle ->
            val bytes = Media.concat(Media.pdf("slow"), ByteArray(20_000))
            val upload = start(bytes, AcceptedMime.PDF)
            Socket(InetAddress.getLoopbackAddress(), idle.port).use { socket ->
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                out.write(
                    ("PATCH /uploads/${upload.uploadId} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${upload.token}\r\n" +
                        "Content-Type: application/offset+octet-stream\r\nUpload-Offset: 0\r\nContent-Length: ${bytes.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(),
                )
                val piece = (bytes.size + 9) / 10
                for (index in 0 until 10) {
                    out.write(bytes, index * piece, minOf(piece, bytes.size - index * piece))
                    out.flush()
                    Thread.sleep(60)
                }
                val answer = socket.getInputStream().readAllBytes().decodeToString()
                assertTrue(answer.startsWith("HTTP/1.1 204"), "10 pieces 60 ms apart, never 150 ms without a byte: ${answer.take(200)}")
            }
            assertEquals(bytes.size.toLong(), TestStore.blobInfo(idle.complete(upload.uploadId)).size)
        }
    }

    @Test
    fun `a chunk still arriving never goes idle, however long it takes, so its room stays held`() {
        val mib = 1024 * 1024
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        TestStore.start(TestStore.Options(clock = clock, env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "${64 * mib}"))).use { slow ->
            val chunk = Media.concat(pdfStart, ByteArray(40_000 - pdfStart.size))
            val upload = start(40_000_000, AcceptedMime.PDF)
            Socket(InetAddress.getLoopbackAddress(), slow.port).use { socket ->
                socket.soTimeout = 10_000
                val out = socket.getOutputStream()
                out.write(
                    ("PATCH /uploads/${upload.uploadId} HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer ${upload.token}\r\n" +
                        "Content-Type: application/offset+octet-stream\r\nUpload-Offset: 0\r\nContent-Length: ${chunk.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(),
                )
                out.write(chunk, 0, 20_000)
                out.flush()
                val data = slow.dir.resolve("uploads/${upload.uploadId}/data")
                val deadline = System.nanoTime() + 5_000_000_000
                while ((Durable.sizeOf(data) ?: 0) < 20_000 && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertEquals(20_000, Files.size(data), "the first half is on disk, the rest still to come")

                clock.advance(Room.UPLOAD_IDLE.toMillis() + 60_000)
                val other = start(30L * mib, AcceptedMime.PDF)
                assertEquals(507, slow.sendChunk(other.uploadId, other.token, 0, pdfStart).status, "the arriving chunk's upload still holds 40 MB")

                out.write(chunk, 20_000, chunk.size - 20_000)
                out.flush()
                val answer = socket.getInputStream().readAllBytes().decodeToString()
                assertTrue(answer.startsWith("HTTP/1.1 204"), answer.take(200))
            }
            assertEquals(40_000_000, slow.store.usedBytes())
        }
    }

    @Test
    fun `bytes a failed write left past the offset are dropped before the next chunk`() {
        val bytes = Media.concat(Media.pdf("stale"), ByteArray(20_000) { 3 })
        val upload = start(bytes, AcceptedMime.PDF)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 0, bytes.copyOf(10_000)).status)
        Files.write(store.dir.resolve("uploads/${upload.uploadId}/data"), ByteArray(50_000) { 9 }, java.nio.file.StandardOpenOption.APPEND)
        assertEquals(204, store.sendChunk(upload.uploadId, upload.token, 10_000, bytes.copyOfRange(10_000, bytes.size)).status)
        val info = TestStore.blobInfo(store.complete(upload.uploadId))
        assertContentEquals(bytes, Files.readAllBytes(store.blobDir(info.blobId).resolve("original")))
    }

    @Test
    fun `a chunk never writes past its length, and one whose body ends short counts what came`() {
        val bytes = Media.concat(Media.pdf("lengths"), ByteArray(10_000))
        val now = Instant.now().epochSecond
        val claims = UploadGrant(GrantEnvelope("archive-api", "archive-store", "test:owner", "jti-lengths-0001", now, now + 600), newId(), newId(), bytes.size.toLong(), "application/pdf")
        val longer = assertFailsWith<StoreException> { store.store.appendChunk(claims, Chunk(0, 10, ByteArrayInputStream(bytes.copyOf(20)))) }
        assertEquals("The chunk is longer than its Content-Length.", longer.publicMessage)
        assertEquals(0L, store.store.uploadStatus(claims).first)
        val shorter = assertFailsWith<StoreException> { store.store.appendChunk(claims, Chunk(0, 5000, ByteArrayInputStream(bytes.copyOf(3000)))) }
        assertEquals("The chunk ended before its Content-Length.", shorter.publicMessage)
        assertEquals(3000L, store.store.uploadStatus(claims).first)
    }
}
