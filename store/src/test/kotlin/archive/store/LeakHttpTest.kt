package archive.store

import archive.openapi.SpecResponse
import archive.store.contract.AcceptedMime
import archive.store.disk.DataDir
import archive.store.service.DiskSpace
import archive.store.service.StoreTuning
import archive.store.testing.FakeTranscoder
import archive.store.testing.Media
import archive.store.testing.StoreHttpTest
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The store runs with a data dir whose name carries a random marker; no
 * answer on any path, right or wrong, may carry it (or the machine's names).
 * The error paths: missing blob, bad and expired grants, quota full and a
 * disk short of room (with no figures), the per-file cap, corrupt uploads, a
 * transcoder failure whose message holds a path, a bad range, a wrong offset,
 * a disk fault, a disk gone, and an unexpected failure. Real ffmpeg's copies
 * are checked for its version in FfmpegTest.
 */
class LeakHttpTest : StoreHttpTest() {
    /** A store of its own over a data dir named with the marker, for the paths that need other settings. */
    private fun markedStore(options: TestStore.Options = TestStore.Options()): TestStore =
        TestStore.start(options, Files.createTempDirectory("${StoreHttpTest.marker}-").also { DataDir.init(it) })

    private fun check(response: SpecResponse, what: String, status: Int) {
        assertEquals(status, response.status, "$what: $response")
        assertNoLeak(response, what)
    }

    /** No room: no figure at all, since the quota, what is stored and what is free tell the size of a disk on the machine. */
    private fun checkNoRoom(response: SpecResponse, what: String) {
        check(response, what, 507)
        val message = response.json().path("error").path("message").asString()
        assertFalse(message.any(Char::isDigit), "$what gives figures: $message")
    }

    @Test
    fun `missing blobs and refused grants say nothing about the machine`() {
        markedStore().use { store ->
            val missing = "f".repeat(32)
            check(store.http.get("/blobs/$missing", store.bearer(TestGrants.view(missing))), "a missing blob", 404)
            check(store.rendition(missing, "original", TestGrants.view(missing)), "a missing blob's bytes", 404)
            check(store.delete(missing), "deleting a missing blob", 404)
            val info = store.put(Media.pdf("kept"), AcceptedMime.PDF)
            check(store.rendition(info.blobId, "display", TestGrants.view(info.blobId)), "a missing copy", 404)
            check(store.rendition(info.blobId, "original", "test-grant.nothing"), "an unknown grant", 401)
            check(store.rendition(info.blobId, "original", TestGrants.view(missing)), "a grant for another blob", 401)
            check(store.rendition(info.blobId, "original", TestGrants.view(info.blobId, expiresIn = -5)), "an expired grant", 401)
            check(store.rendition(info.blobId, "original", TestGrants.delete(info.blobId)), "a grant for another action", 401)
            val range = store.rendition(info.blobId, "original", TestGrants.view(info.blobId), headers = mapOf("Range" to "bytes=99999999-"))
            check(range, "a range past the end", 416)
            check(store.complete(TestStore.newId()), "an unknown upload", 404)
        }
    }

    @Test
    fun `quota, the per-file cap, corrupt uploads, wrong offsets and refused uploads say nothing about the machine`() {
        markedStore(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "1000000", "ARCHIVE_STORE_MAX_FILE_BYTES" to "900000"))).use { store ->
            fun started(size: Long, mime: AcceptedMime): Pair<String, String> {
                val id = TestStore.newId()
                return id to TestGrants.upload(id, TestStore.newId(), size, mime.wire)
            }
            val (capId, cap) = started(900_001, AcceptedMime.PDF)
            check(store.sendChunk(capId, cap, 0, Media.pdf()), "over the per-file cap", 413)
            val (holdId, hold) = started(800_000, AcceptedMime.PDF)
            check(store.sendChunk(holdId, hold, 0, Media.pdf()), "the first chunk", 204)
            val (fullId, full) = started(300_000, AcceptedMime.PDF)
            checkNoRoom(store.sendChunk(fullId, full, 0, Media.pdf()), "over the quota")
            check(store.sendChunk(holdId, hold, 5, Media.pdf()), "a wrong offset", 409)
            check(store.abort(holdId, hold), "an abort", 204)

            val (htmlId, html) = started(Media.HTML.size.toLong(), AcceptedMime.PDF)
            check(store.sendChunk(htmlId, html, 0, Media.HTML), "HTML", 415)
            check(store.head(htmlId, html), "a refused upload's offset", 409)
            check(store.complete(htmlId), "completing a refused upload", 415)
            for ((name, bytes) in listOf(
                "a cut-short MP4" to Media.movie(noMoov = true),
                "an MJPEG MOV" to Media.movie(brand = "qt", tracks = listOf(Media.Track("vide", "jpeg"))),
            )) {
                check(store.complete(store.upload(bytes, AcceptedMime.QUICKTIME)), name, 415)
            }
        }
    }

    @Test
    fun `a disk short of room gives no figures either`() {
        markedStore(TestStore.Options(diskSpace = DiskSpace { 300L * 1024 * 1024 })).use { store ->
            val id = TestStore.newId()
            val token = TestGrants.upload(id, TestStore.newId(), 50L * 1024 * 1024, AcceptedMime.PDF.wire)
            checkNoRoom(store.sendChunk(id, token, 0, Media.pdf()), "the disk short of room")
        }
    }

    @Test
    fun `a transcoder failure whose message names the data dir stays in info json, off the wire`() {
        lateinit var dir: java.nio.file.Path
        val failing = FakeTranscoder(fail = true) { "ffmpeg failed: cannot open $dir/blobs/x/original" }
        markedStore(TestStore.Options(transcoder = failing)).use { store ->
            dir = store.dir
            val info = store.put(Media.movie(brand = "qt", tracks = listOf(Media.Track("vide", "hvc1"))), AcceptedMime.QUICKTIME)
            store.store.idle()
            val answer = store.http.get("/blobs/${info.blobId}", store.bearer(TestGrants.view(info.blobId)))
            check(answer, "a failed copy's info", 200)
            assertEquals("failed", answer.json().path("derivative").asString())
            check(store.rendition(info.blobId, "display", TestGrants.view(info.blobId)), "a failed copy's bytes", 404)
            assertTrue(store.dir.toString() in store.stored(info.blobId).path("failure").asString(), "the reason is kept on disk")
        }
    }

    @Test
    fun `a disk fault, a disk gone and an unexpected failure say nothing about the machine`() {
        markedStore(TestStore.Options(tuning = StoreTuning(diskCheckCache = Duration.ZERO))).use { store ->
            val bytes = Media.concat(Media.pdf(), ByteArray(20_000))
            val id = TestStore.newId()
            val token = TestGrants.upload(id, TestStore.newId(), bytes.size.toLong(), "application/pdf")
            check(store.sendChunk(id, token, 0, bytes.copyOf(10_000)), "the first chunk", 204)
            val data = store.dir.resolve("uploads/$id/data")
            Files.delete(data)
            Files.createSymbolicLink(data, Files.createDirectories(store.dir.resolve("tmp/not-a-file")))
            check(store.sendChunk(id, token, 10_000, bytes.copyOfRange(10_000, bytes.size)), "a disk fault", 503)

            val pending = store.upload(Media.pdf("pending"), AcceptedMime.PDF)
            val blobs = store.dir.resolve("blobs")
            Files.setPosixFilePermissions(blobs, PosixFilePermissions.fromString("r-x------"))
            try {
                check(store.complete(pending), "an unexpected failure", 500)
            } finally {
                Files.setPosixFilePermissions(blobs, PosixFilePermissions.fromString("rwx------"))
            }

            val away = store.dir.resolveSibling("${store.dir.fileName}-away")
            Files.move(store.dir, away)
            Files.createDirectory(store.dir)
            try {
                check(store.http.get("/health"), "the disk gone", 503)
                check(store.complete(pending), "completing with the disk gone", 503)
            } finally {
                Files.delete(store.dir)
                Files.move(away, store.dir)
            }
        }
    }

    private val upload = "00000000-0000-4000-8000-000000000001"
    private val blob = "0123456789abcdef0123456789abcdef"

    @Test
    fun `refused and unknown requests never mention the data dir or the machine`() {
        val attempts = listOf(
            "HEAD" to "/uploads/$upload",
            "PATCH" to "/uploads/$upload",
            "DELETE" to "/uploads/$upload",
            "POST" to "/uploads/$upload/complete",
            "GET" to "/blobs/$blob",
            "DELETE" to "/blobs/$blob",
            "GET" to "/blobs/$blob/original",
            "GET" to "/blobs/$blob/original?grant=not-a-grant",
            "GET" to "/blobs/$blob/..%2F..%2Fsecret",
            "GET" to "/blobs/..%2F..%2F$blob",
            "GET" to "/uploads/%2e%2e",
            "GET" to "/${StoreHttpTest.marker}",
            "TRACE" to "/health",
        )
        for ((method, path) in attempts) {
            val variants = listOf(
                emptyMap(),
                mapOf("Authorization" to "Bearer x.y.z"),
                mapOf("Range" to "bytes=99999999-"),
                mapOf("Origin" to "https://elsewhere.example"),
                mapOf("Origin" to WEB_ORIGIN, "Access-Control-Request-Method" to "PUT"),
            )
            for (headers in variants) {
                val response = http.raw(method, path, headers = headers)
                assertTrue(response.status >= 400, "$method $path answered ${response.status}")
                assertNoLeak(response, "$method $path $headers")
            }
        }
    }

    @Test
    fun `broken HTTP gets no server details`() {
        for (request in listOf(
            "GET /blobs/%zz HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
            "GET /health HTTP/1.1\r\nHost: x\r\nX-Big: ${"a".repeat(20_000)}\r\nConnection: close\r\n\r\n",
            "BREW /health HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        )) {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.getOutputStream().write(request.toByteArray())
                val answer = socket.getInputStream().readAllBytes().decodeToString()
                assertTrue(answer.startsWith("HTTP/1.1 4"), answer.take(200))
                for (word in listOf("Tomcat", "Apache", "Spring", "java", "Exception", StoreHttpTest.marker)) {
                    assertTrue(word !in answer, "the answer names $word: ${answer.take(500)}")
                }
            }
        }
    }
}
