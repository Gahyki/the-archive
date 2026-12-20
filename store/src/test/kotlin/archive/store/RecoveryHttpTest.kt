package archive.store

import archive.grant.TestClock
import archive.store.contract.AcceptedMime
import archive.store.contract.DerivativeState
import archive.store.disk.DataDir
import archive.store.disk.Durable
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.StoredBlob
import archive.store.disk.Syncs
import archive.store.disk.UploadState
import archive.store.service.DiskSpace
import archive.store.service.StoreTuning
import archive.store.testing.FakeTranscoder
import archive.store.testing.Media
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import archive.store.testing.TestStore.Companion.newId
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What survives a restart, what start-up cleans or finishes, and a disk that goes away while the store runs. */
@ExtendWith(OutputCaptureExtension::class)
class RecoveryHttpTest {
    private fun uploadRecord(store: TestStore, uploadId: String): Path = store.dir.resolve("uploads/$uploadId/upload.json")

    private fun moved(dir: Path): Path = dir.resolveSibling("${dir.fileName}-away")

    @Test
    fun `used bytes, reservations and offsets survive a restart, and the upload resumes after it`() {
        var store = TestStore.start(TestStore.Options(env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "10000000")))
        try {
            val first = Media.pdf("one")
            val second = Media.concat(Media.jpeg(dateTimeOriginal = "2001:02:03 04:05:06"), ByteArray(30_000))
            store.put(first, AcceptedMime.PDF)
            store.put(second, AcceptedMime.JPEG)
            val partial = Media.concat(Media.pdf("partial"), ByteArray(200_000) { 1 })
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), partial.size.toLong(), "application/pdf")
            assertEquals(204, store.sendChunk(uploadId, token, 0, partial.copyOf(70_000)).status)

            val expected = (first.size + second.size + partial.size).toLong()
            assertEquals(expected, store.store.usedBytes())
            val rest = 10_000_000 - expected

            store = store.restart()
            assertEquals(expected, store.store.usedBytes())
            val tooBigId = newId()
            val tooBig = TestGrants.upload(tooBigId, newId(), rest + 1, "application/pdf")
            assertEquals(507, store.sendChunk(tooBigId, tooBig, 0, Media.pdf("x")).status, "the partial upload still holds its room")
            assertEquals("70000", store.head(uploadId, token).header("Upload-Offset"))
            assertEquals(204, store.sendChunk(uploadId, token, 70_000, partial.copyOfRange(70_000, partial.size)).status)
            assertEquals(partial.size.toLong(), TestStore.blobInfo(store.complete(uploadId)).size)
            assertEquals(expected, store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `after a restart, an upload that was already idle still holds only what it wrote`() {
        val clock = TestClock(Instant.parse("2026-02-01T00:00:00Z"))
        var store = TestStore.start(TestStore.Options(clock = clock, env = mapOf("ARCHIVE_STORE_QUOTA_BYTES" to "1000000")))
        try {
            val bytes = Media.concat(Media.pdf("cut off"), ByteArray(800_000))
            val uploadId = newId()
            val token = TestGrants.upload(uploadId, newId(), bytes.size.toLong(), "application/pdf")
            assertEquals(204, store.sendChunk(uploadId, token, 0, bytes.copyOf(100_000)).status)
            clock.now = Instant.parse("2026-02-01T01:00:00Z")
            store = store.restart()
            assertEquals(100_000, store.store.usedBytes())
            store.upload(Media.concat(Media.pdf("other"), ByteArray(800_000)), AcceptedMime.PDF)
            assertEquals(507, store.sendChunk(uploadId, token, 100_000, bytes.copyOfRange(100_000, bytes.size)).status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `health says only that the store is up - no sizes, no activity, no paths`() {
        TestStore.start(TestStore.Options(transcoder = FakeTranscoder())).use { store ->
            val bytes = Media.concat(Media.pdf("partial"), ByteArray(1))
            val uploadId = newId()
            store.sendChunk(uploadId, TestGrants.upload(uploadId, newId(), bytes.size + 10L, "application/pdf"), 0, bytes)
            val response = store.http.get("/health")
            assertEquals(200, response.status)
            assertEquals("""{"status":"ok"}""", response.text)
        }
    }

    @Test
    fun `when the disk goes away while the store runs - 503 everywhere, and nothing written into the empty folder`() {
        val store = TestStore.start(TestStore.Options(tuning = StoreTuning(diskCheckCache = Duration.ZERO)))
        val away = moved(store.dir)
        try {
            val info = store.put(Media.pdf("kept"), AcceptedMime.PDF)
            val sent = Media.pdf("sent, not completed")
            val folderId = newId()
            val sentId = store.upload(sent, AcceptedMime.PDF, folderId = folderId)
            val sentToken = TestGrants.upload(sentId, folderId, sent.size.toLong(), "application/pdf")
            Files.move(store.dir, away)
            Files.createDirectory(store.dir)

            assertEquals(503, store.head(sentId, sentToken).status, "no offset from memory for a disk that isn't there")
            val finish = store.complete(sentId)
            assertEquals(503, finish.status)
            assertEquals("store_unavailable", finish.errorCode())
            val health = store.http.get("/health")
            assertEquals(503, health.status)
            assertEquals("store_unavailable", health.errorCode())
            val fresh = Media.pdf("new")
            val freshId = newId()
            assertEquals(503, store.sendChunk(freshId, TestGrants.upload(freshId, newId(), fresh.size.toLong(), "application/pdf"), 0, fresh).status)
            assertEquals(503, store.delete(info.blobId).status, "never a 404 the api would take as done")
            assertEquals(503, store.http.get("/blobs/${info.blobId}", store.bearer(TestGrants.view(info.blobId))).status)
            assertEquals(503, store.rendition(info.blobId, "original", TestGrants.view(info.blobId)).status)
            assertEquals(emptyList(), store.names(""), "the empty mount folder stays empty")

            Files.delete(store.dir)
            Files.move(away, store.dir)
            assertEquals(200, store.http.get("/health").status)
            assertEquals(204, store.delete(info.blobId).status)
        } finally {
            Durable.deleteTree(away)
            store.close()
        }
    }

    @Test
    fun `another store's folder in its place is refused too`() {
        val store = TestStore.start(TestStore.Options(tuning = StoreTuning(diskCheckCache = Duration.ZERO)))
        val other = TestStore.makeDataDir()
        val away = moved(store.dir)
        try {
            Thread.sleep(5)
            Files.move(store.dir, away)
            Files.move(other, store.dir)
            assertEquals(503, store.http.get("/health").status)
        } finally {
            Durable.deleteTree(away)
            Durable.deleteTree(other)
            store.close()
        }
    }

    @Test
    fun `a complete cut short after its record was written is finished at the next start`() {
        var store = TestStore.start()
        try {
            val bytes = Media.pdf("interrupted")
            val uploadId = store.upload(bytes, AcceptedMime.PDF)
            store.stop()
            val blobId = "c".repeat(32)
            val record = TestStore.JSON.readTree(Files.readAllBytes(uploadRecord(store, uploadId))) as tools.jackson.databind.node.ObjectNode
            val blob = """{"format":1,"blobId":"$blobId","kind":"pdf","mime":"application/pdf","size":${bytes.size},"capturedOn":null,
                "derivative":"not-needed","renditions":{"original":{"mime":"application/pdf","size":${bytes.size}}},"uploadId":"$uploadId",
                "createdAt":"2026-01-01T00:00:00.000Z","plan":{"display":{"type":"none"},"poster":"none"},"poster":"none",
                "orientation":null,"durationSeconds":null}"""
            record.put("state", "completing").put("blobId", blobId).set("blob", TestStore.JSON.readTree(blob))
            Files.write(uploadRecord(store, uploadId), TestStore.JSON.writeValueAsBytes(record))
            Files.createDirectories(store.blobDir(blobId))

            store = store.restart()
            assertEquals(blobId, TestStore.blobInfo(store.complete(uploadId)).blobId)
            assertContentEquals(bytes, store.rendition(blobId, "original", TestGrants.view(blobId)).body)
            assertEquals(bytes.size.toLong(), store.store.usedBytes())
            val saved = Records.readUpload(uploadRecord(store, uploadId)).valueOrNull()!!
            assertEquals(UploadState.COMPLETED, saved.state)
            assertNull(saved.blob)
        } finally {
            store.close()
        }
    }

    @Test
    fun `tmp and trash are emptied at start, and a blob folder without a readable info json is left alone and still counted`() {
        var store = TestStore.start()
        try {
            store.stop()
            Files.writeString(store.dir.resolve("tmp/0123456789abcdef.mp4"), "half a transcode")
            Files.createDirectories(store.dir.resolve("trash/fedcba9876543210"))
            val stray = "d".repeat(32)
            Files.createDirectories(store.blobDir(stray))
            Files.write(store.blobDir(stray).resolve("original"), ByteArray(1234))
            val corrupt = "e".repeat(32)
            Files.createDirectories(store.blobDir(corrupt))
            Files.write(store.blobDir(corrupt).resolve("original"), ByteArray(100))
            Files.writeString(store.blobDir(corrupt).resolve("info.json"), "{ not json")

            store = store.restart()
            assertEquals(emptyList(), store.names("tmp"))
            assertEquals(emptyList(), store.names("trash"))
            assertEquals(listOf("original"), store.names("blobs/dd/$stray"))
            assertEquals(listOf("info.json", "original"), store.names("blobs/ee/$corrupt"))
            assertEquals(1334, store.store.usedBytes())
            assertEquals(404, store.http.get("/blobs/$stray", store.bearer(TestGrants.view(stray))).status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `partial uploads idle past 24 h are removed by the sweep and at start, and fresh ones stay`() {
        val clock = TestClock(Instant.parse("2026-01-01T00:00:00Z"))
        var store = TestStore.start(TestStore.Options(clock = clock))
        try {
            val stale = Media.concat(Media.pdf("stale"), ByteArray(10_000))
            val staleId = newId()
            store.sendChunk(staleId, TestGrants.upload(staleId, newId(), stale.size.toLong(), "application/pdf"), 0, stale.copyOf(5000))
            clock.now = Instant.parse("2026-01-01T23:00:00Z")
            val fresh = Media.concat(Media.pdf("fresh"), ByteArray(10_000))
            val freshId = newId()
            store.sendChunk(freshId, TestGrants.upload(freshId, newId(), fresh.size.toLong(), "application/pdf"), 0, fresh.copyOf(5000))

            clock.now = Instant.parse("2026-01-02T01:00:00Z")
            assertEquals(1, store.store.sweep())
            assertFalse(staleId in store.names("uploads"))
            assertTrue(freshId in store.names("uploads"))
            assertEquals(5000, store.store.usedBytes(), "idle for 2 h, it holds only what it wrote")

            clock.now = Instant.parse("2026-01-03T00:00:00Z")
            store = store.restart()
            assertFalse(freshId in store.names("uploads"))
            assertEquals(0, store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `a copy or poster missing from disk is made again at start`() {
        val transcoder = FakeTranscoder()
        var store = TestStore.start(TestStore.Options(transcoder = transcoder))
        try {
            val video = store.put(Media.movie(brand = "qt", tracks = listOf(Media.Track("vide", "hvc1"))), AcceptedMime.QUICKTIME)
            val photo = store.put(Media.jpeg(), AcceptedMime.JPEG)
            store.store.idle()
            store.stop()
            Files.delete(store.blobDir(video.blobId).resolve("display"))
            Files.delete(store.blobDir(photo.blobId).resolve("poster"))
            store = store.restart()
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(video.blobId).derivative)
            assertEquals(2, transcoder.displayCalls().size)
            assertEquals("fake poster jpeg", store.rendition(photo.blobId, "poster", TestGrants.view(photo.blobId)).text)
        } finally {
            store.close()
        }
    }

    @Test
    fun `at start, a copy checks for room only once every blob is counted`() {
        var store = TestStore.start()
        try {
            val movie = Media.movie(brand = "qt", mdatBytes = 200_000)
            val blobs = List(2) { store.put(movie, AcceptedMime.QUICKTIME).blobId }
            val used = store.store.usedBytes()
            store.stop()
            // Without info.json, each blob is sniffed again at start and written before its bytes are counted.
            blobs.forEach { Files.delete(store.blobDir(it).resolve("info.json")) }
            // Each write the start makes waits for a copy to check for room, or half a second.
            val starter = AtomicReference<Thread>()
            val checked = CountDownLatch(1)
            val syncs = object : Syncs {
                override fun file(path: Path) {
                    starter.compareAndSet(null, Thread.currentThread())
                    if (Thread.currentThread() == starter.get()) {
                        checked.await(500, TimeUnit.MILLISECONDS)
                    }
                    Syncs.Disk.file(path)
                }

                override fun dir(path: Path) = Syncs.Disk.dir(path)
            }
            val diskSpace = DiskSpace { _ ->
                if (Thread.currentThread() != starter.get()) {
                    checked.countDown()
                }
                1L shl 50
            }
            val transcoder = FakeTranscoder()
            store = store.restart {
                it.copy(
                    transcoder = transcoder,
                    syncs = syncs,
                    diskSpace = diskSpace,
                    env = it.env + ("ARCHIVE_STORE_QUOTA_BYTES" to (used + movie.size / 2).toString()),
                )
            }
            store.store.idle()
            assertEquals(emptyList(), transcoder.displayCalls(), "the quota has room for neither copy")
            assertEquals(used, store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `complete stays retryable for as long as the blob exists, and deleting the blob forgets the upload`() {
        val clock = TestClock(Instant.parse("2026-03-01T00:00:00Z"))
        var store = TestStore.start(TestStore.Options(clock = clock))
        try {
            val uploadId = store.upload(Media.pdf("months"), AcceptedMime.PDF)
            val first = TestStore.blobInfo(store.complete(uploadId))
            clock.now = Instant.parse("2026-06-01T00:00:00Z")
            assertEquals(0, store.store.sweep())
            store = store.restart()
            val retried = store.complete(uploadId)
            assertEquals(200, retried.status, "three months on, with a restart between")
            assertEquals(first.blobId, TestStore.blobInfo(retried).blobId)

            assertEquals(204, store.delete(first.blobId).status)
            val gone = store.complete(uploadId)
            assertEquals(404, gone.status)
            assertEquals("not_found", gone.errorCode())
            assertFalse(uploadId in store.names("uploads"), "the record went with the blob")
        } finally {
            store.close()
        }
    }

    @Test
    fun `at start, a completed record whose blob is gone is dropped, and one whose blob is there stays`() {
        var store = TestStore.start()
        try {
            val keptId = store.upload(Media.pdf("kept"), AcceptedMime.PDF)
            val kept = TestStore.blobInfo(store.complete(keptId))
            val lostId = store.upload(Media.pdf("lost"), AcceptedMime.PDF)
            val lost = TestStore.blobInfo(store.complete(lostId))
            store.stop()
            Durable.deleteTree(store.blobDir(lost.blobId))
            store = store.restart()
            assertTrue(keptId in store.names("uploads"))
            assertFalse(lostId in store.names("uploads"))
            assertEquals(kept.blobId, TestStore.blobInfo(store.complete(keptId)).blobId)
            assertEquals(404, store.complete(lostId).status)
        } finally {
            store.close()
        }
    }

    @Test
    fun `a refused upload's record goes after 24 h, and at start partial bytes past the declared size are dropped`() {
        val clock = TestClock(Instant.parse("2026-04-01T00:00:00Z"))
        var store = TestStore.start(TestStore.Options(clock = clock))
        try {
            val refusedId = newId()
            val zip = Media.concat(Media.ZIP, ByteArray(5000))
            assertEquals(415, store.sendChunk(refusedId, TestGrants.upload(refusedId, newId(), zip.size.toLong(), "application/pdf"), 0, zip).status)
            clock.now = Instant.parse("2026-04-01T23:00:00Z")
            assertEquals(0, store.store.sweep())
            val bytes = Media.concat(Media.pdf("long"), ByteArray(10_000))
            val longId = newId()
            assertEquals(204, store.sendChunk(longId, TestGrants.upload(longId, newId(), bytes.size.toLong(), "application/pdf"), 0, bytes.copyOf(5000)).status)
            clock.now = Instant.parse("2026-04-02T01:00:00Z")
            assertEquals(1, store.store.sweep())
            assertFalse(refusedId in store.names("uploads"))

            store.stop()
            Files.write(store.dir.resolve("uploads/$longId/data"), ByteArray(bytes.size + 1))
            store = store.restart()
            assertFalse(longId in store.names("uploads"))
            assertEquals(0, store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `a complete that failed halfway is never swept, and a retry finishes it`() {
        val clock = TestClock(Instant.parse("2026-05-01T00:00:00Z"))
        TestStore.start(TestStore.Options(clock = clock)).use { store ->
            val blobs = store.dir.resolve("blobs")
            try {
                val bytes = Media.pdf("halfway")
                val uploadId = store.upload(bytes, AcceptedMime.PDF)
                Files.setPosixFilePermissions(blobs, PosixFilePermissions.fromString("r-x------"))
                assertEquals(500, store.complete(uploadId).status)
                clock.now = Instant.parse("2026-05-09T00:00:00Z")
                assertEquals(0, store.store.sweep())
                Files.setPosixFilePermissions(blobs, PosixFilePermissions.fromString("rwx------"))
                val retried = store.complete(uploadId)
                assertEquals(200, retried.status)
                val info = TestStore.blobInfo(retried)
                assertEquals(bytes.size.toLong(), store.store.usedBytes())
                assertContentEquals(bytes, store.rendition(info.blobId, "original", TestGrants.view(info.blobId)).body)
            } finally {
                Files.setPosixFilePermissions(blobs, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    @Test
    fun `a blob is 404 only after a fresh look shows the disk is there`() {
        val store = TestStore.start(TestStore.Options(tuning = StoreTuning(diskCheckCache = Duration.ofMinutes(1))))
        val away = moved(store.dir)
        try {
            val info = store.put(Media.pdf("cached"), AcceptedMime.PDF)
            Files.move(store.dir, away)
            Files.createDirectory(store.dir)
            assertEquals(503, store.delete(info.blobId).status)
        } finally {
            Durable.deleteTree(away)
            store.close()
        }
    }

    @Test
    fun `an upload folder left alone (bytes, an unreadable record) isn't overwritten by a new start`(output: CapturedOutput) {
        var store = TestStore.start()
        try {
            store.stop()
            val uploadId = newId()
            val dir = Files.createDirectory(store.dir.resolve("uploads/$uploadId"))
            Files.writeString(dir.resolve("data"), "keep these bytes")
            Files.writeString(dir.resolve("upload.json"), "{ broken")
            store = store.restart()
            val from = output.all.length
            val bytes = Media.pdf("again")
            assertEquals(409, store.sendChunk(uploadId, TestGrants.upload(uploadId, newId(), bytes.size.toLong(), "application/pdf"), 0, bytes).status)
            assertEquals("keep these bytes", Files.readString(dir.resolve("data")))
            val logged = output.all.substring(from)
            assertTrue("already there without a readable record" in logged, logged)
            assertFalse(uploadId in logged, "a request's line names no id the caller sent")
        } finally {
            store.close()
        }
    }

    @Test
    fun `a folder without the marker is refused, and a missing one is made only when allowed`() {
        val root = Files.createTempDirectory("archive-open-test-")
        try {
            val mountPoint = Files.createDirectory(root.resolve("mnt"))
            val refused = kotlin.runCatching { DataDir.open(mountPoint, createIfMissing = true) }.exceptionOrNull()
            assertTrue(refused?.message.orEmpty().contains("isn't an Archive store"), refused.toString())
            assertEquals(emptyList(), Durable.list(mountPoint))
            assertTrue(kotlin.runCatching { DataDir.open(root.resolve("nowhere"), createIfMissing = false) }.isFailure)
            assertFalse(Files.exists(root.resolve("nowhere")))

        } finally {
            Durable.deleteTree(root)
        }
    }

    @Test
    fun `an info json the store rebuilt keeps pointing at its upload`() {
        var store = TestStore.start()
        try {
            val uploadId = store.upload(Media.pdf("rebuilt"), AcceptedMime.PDF)
            val info = TestStore.blobInfo(store.complete(uploadId))
            store.stop()
            Files.write(store.blobDir(info.blobId).resolve("info.json"), ByteArray(0))
            store = store.restart()
            val rebuilt = Records.readBlob(store.blobDir(info.blobId).resolve("info.json")).valueOrNull() as StoredBlob
            assertEquals(uploadId, rebuilt.uploadId)
        } finally {
            store.close()
        }
    }
}
