package archive.store

import archive.store.contract.AcceptedMime
import archive.store.contract.DerivativeState
import archive.store.contract.PartialDate
import archive.store.disk.DataDir
import archive.store.disk.Durable
import archive.store.disk.Syncs
import archive.store.testing.FakeTranscoder
import archive.store.testing.Media
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every flush, in order: a file's bytes as they were when it was flushed, or a folder. */
class RecordingSyncs : Syncs {
    class Synced(val path: Path, val content: ByteArray?)

    val synced = CopyOnWriteArrayList<Synced>()

    @Volatile
    var recording = true

    override fun file(path: Path) {
        if (recording) {
            synced += Synced(path, Files.readAllBytes(path))
        }
        Syncs.Disk.file(path)
    }

    override fun dir(path: Path) {
        if (recording) {
            synced += Synced(path, null)
        }
        Syncs.Disk.dir(path)
    }

    fun paths() = synced.map { it.path }

    fun indexOfContent(bytes: ByteArray) = synced.indexOfFirst { it.content?.contentEquals(bytes) == true }
}

/** What is flushed before an answer, so a power cut after it can't lose the change; and what start-up repairs. */
class DurabilityHttpTest {
    private val hevcMov = Media.movie(brand = "qt", compatible = listOf("qt"), tracks = listOf(Media.Track("vide", "hvc1")))

    @Test
    fun `complete answers only once the blob is on disk for good - files flushed before their rename, folders after`() {
        val syncs = RecordingSyncs()
        TestStore.start(TestStore.Options(syncs = syncs)).use { store ->
            val bytes = Media.pdf("durable")
            val uploadId = store.upload(bytes, AcceptedMime.PDF)
            assertTrue(store.dir.resolve("uploads") in syncs.paths(), "uploads/ once the upload's folder is made")
            val info = TestStore.blobInfo(store.complete(uploadId))
            syncs.recording = false
            val dir = store.blobDir(info.blobId)
            assertTrue(syncs.synced.any { it.path.endsWith("uploads/$uploadId/data") && it.content.contentEquals(bytes) }, "the bytes")
            val infoJson = Files.readAllBytes(dir.resolve("info.json"))
            val infoSynced = syncs.indexOfContent(infoJson)
            assertTrue(infoSynced >= 0, "info.json's text before its rename")
            val record = Files.readAllBytes(store.dir.resolve("uploads/$uploadId/upload.json"))
            val recordSynced = syncs.indexOfContent(record)
            assertTrue(recordSynced >= 0, "the completed record's text")
            for (folder in listOf(dir.parent, store.dir.resolve("blobs"))) {
                assertTrue(folder in syncs.paths(), "folder $folder")
            }
            assertTrue(syncs.paths().lastIndexOf(dir) > infoSynced, "the blob's folder after info.json (and the original) moved in")
            assertTrue(syncs.paths().lastIndexOf(store.dir.resolve("uploads/$uploadId")) > recordSynced, "the upload's folder after its record moved in")
        }
    }

    @Test
    fun `a playable copy is flushed before it is filed, and its folder after`() {
        val syncs = RecordingSyncs()
        TestStore.start(TestStore.Options(syncs = syncs, transcoder = FakeTranscoder())).use { store ->
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            syncs.recording = false
            val dir = store.blobDir(info.blobId)
            val display = Files.readAllBytes(dir.resolve("display"))
            val copied = syncs.synced.indexOfFirst { it.path.startsWith(store.dir.resolve("tmp")) && it.content.contentEquals(display) }
            assertTrue(copied >= 0, "the copy's bytes, while still in tmp/")
            val infoSynced = syncs.indexOfContent(Files.readAllBytes(dir.resolve("info.json")))
            assertTrue(infoSynced > copied, "then the info.json that lists it")
            assertTrue(syncs.synced.drop(infoSynced).any { it.path == dir }, "then its folder")
        }
    }

    @Test
    fun `an info json left empty by a crash is rebuilt from the original at start`() {
        var store = TestStore.start()
        try {
            val bytes = Media.jpeg(dateTimeOriginal = "2009:09:09 09:09:09")
            val info = store.put(bytes, AcceptedMime.JPEG)
            store.stop()
            Files.write(store.blobDir(info.blobId).resolve("info.json"), ByteArray(0))
            store = store.restart()
            val rebuilt = store.info(info.blobId)
            assertEquals(AcceptedMime.JPEG to bytes.size.toLong(), rebuilt.mime to rebuilt.size)
            assertEquals(DerivativeState.NOT_NEEDED, rebuilt.derivative)
            assertEquals(PartialDate(2009, 9, 9), rebuilt.capturedOn)
            assertContentEquals(bytes, store.rendition(info.blobId, "original", TestGrants.view(info.blobId)).body)
            assertEquals(bytes.size.toLong(), store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `an info json of another format is left alone, not overwritten`() {
        var store = TestStore.start()
        try {
            val info = store.put(Media.pdf("newer"), AcceptedMime.PDF)
            store.stop()
            val file = store.blobDir(info.blobId).resolve("info.json")
            val newer = """{"format":2,"blobId":"${info.blobId}"}""" + "\n"
            Files.writeString(file, newer)
            store = store.restart()
            assertEquals(newer, Files.readString(file))
        } finally {
            store.close()
        }
    }

    @Test
    fun `a copy or poster left empty by a crash is made again at start, not served cut short`() {
        val transcoder = FakeTranscoder()
        var store = TestStore.start(TestStore.Options(transcoder = transcoder))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            store.stop()
            Files.write(store.blobDir(info.blobId).resolve("display"), ByteArray(0))
            Files.write(store.blobDir(info.blobId).resolve("poster"), ByteArray(0))
            store = store.restart()
            store.store.idle()
            val token = TestGrants.view(info.blobId, "clip.mov")
            assertEquals("fake mp4", store.rendition(info.blobId, "display", token).text)
            assertEquals("fake poster jpeg", store.rendition(info.blobId, "poster", token).text)
            assertEquals(4, transcoder.calls.size)
            assertEquals(info.size + "fake mp4".length + "fake poster jpeg".length, store.store.usedBytes())
        } finally {
            store.close()
        }
    }

    @Test
    fun `a complete cut short after info json was written is finished at start, its folder flushed again`() {
        var store = TestStore.start()
        try {
            val uploadId = store.upload(Media.pdf("late"), AcceptedMime.PDF)
            val info = TestStore.blobInfo(store.complete(uploadId))
            store.stop()
            val recordFile = store.dir.resolve("uploads/$uploadId/upload.json")
            val record = TestStore.JSON.readTree(Files.readAllBytes(recordFile)) as ObjectNode
            record.put("state", "completing").set("blob", TestStore.JSON.readTree(Files.readAllBytes(store.blobDir(info.blobId).resolve("info.json"))))
            Files.write(recordFile, TestStore.JSON.writeValueAsBytes(record))
            val syncs = RecordingSyncs()
            store = store.restart { it.copy(syncs = syncs) }
            assertTrue(store.blobDir(info.blobId) in syncs.paths())
            assertEquals("completed", TestStore.JSON.readTree(Files.readAllBytes(recordFile)).path("state").asString())
        } finally {
            store.close()
        }
    }

    @Test
    fun `a delete answers once the blob's folder is gone for good`() {
        val syncs = RecordingSyncs()
        TestStore.start(TestStore.Options(syncs = syncs)).use { store ->
            val info = store.put(Media.pdf("gone"), AcceptedMime.PDF)
            syncs.synced.clear()
            assertEquals(204, store.delete(info.blobId).status)
            assertTrue(store.blobDir(info.blobId).parent in syncs.paths())
        }
    }

    @Test
    fun `init flushes the marker and the folder that holds it`() {
        val parent = Files.createTempDirectory("archive-init-test-")
        try {
            val syncs = RecordingSyncs()
            val dir = parent.resolve("store")
            DataDir.init(dir, syncs = syncs)
            val marker = Files.readAllBytes(dir.resolve(DataDir.MARKER_FILE))
            assertTrue(syncs.indexOfContent(marker) >= 0, "the marker's bytes")
            assertTrue(dir in syncs.paths(), "the store folder")
            assertTrue(parent in syncs.paths(), "the folder the store folder was made in")
        } finally {
            Durable.deleteTree(parent)
        }
    }

    @Test
    fun `a video whose info json was lost gets its copy and poster made again from the original`() {
        val transcoder = FakeTranscoder()
        var store = TestStore.start(TestStore.Options(transcoder = transcoder))
        try {
            val info = store.put(hevcMov, AcceptedMime.QUICKTIME)
            store.store.idle()
            store.stop()
            Files.write(store.blobDir(info.blobId).resolve("info.json"), ByteArray(0))
            store = store.restart()
            store.store.idle()
            assertEquals(DerivativeState.READY, store.info(info.blobId).derivative)
            assertEquals(4, transcoder.calls.size, "copy and poster, twice")
            assertEquals(info.size + "fake mp4".length + "fake poster jpeg".length, store.store.usedBytes())
        } finally {
            store.close()
        }
    }
}
