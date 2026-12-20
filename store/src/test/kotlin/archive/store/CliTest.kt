package archive.store

import archive.store.contract.AcceptedMime
import archive.store.disk.DataDir
import archive.store.disk.DataDirException
import archive.store.disk.Durable
import archive.store.testing.Media
import archive.store.testing.TestStore
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** init and info, with the folder from env only, and serving refusing a folder init didn't make. */
@ExtendWith(OutputCaptureExtension::class)
class CliTest {
    private val root = Files.createTempDirectory("archive-cli-test-")

    @AfterTest
    fun cleanup() = Durable.deleteTree(root)

    private class Run(val code: Int, val out: String, val err: String)

    private fun cli(vararg args: String, dataDir: Path? = null): Run {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val env = mapOf("ARCHIVE_STORE_DATA_DIR" to dataDir?.toString())
        val code = StoreCli.run(args.toList(), { env[it] }, PrintStream(out, true), PrintStream(err, true))
        return Run(code, out.toString(), err.toString())
    }

    @Test
    fun `init makes an empty folder (or a fresh disk with lost+found) a store, once`() {
        val disk = Files.createDirectories(root.resolve("disk").resolve("lost+found")).parent
        val first = cli("init", dataDir = disk)
        assertEquals(0, first.code)
        assertContains(first.out, "Made the data dir an Archive store.")
        assertEquals(listOf(".archive-store", "blobs", "lost+found", "tmp", "trash", "uploads"), Durable.list(disk).map { it.fileName.toString() }.sorted())
        assertEquals(1, TestStore.JSON.readTree(Files.readAllBytes(disk.resolve(".archive-store"))).path("format").asInt())
        assertContains(cli("init", dataDir = disk).out, "already an Archive store")

        val info = cli("info", dataDir = disk)
        assertEquals(0, info.code)
        assertContains(info.out, "Files: 0")
        assertContains(info.out, "Disk free: ")
        assertTrue(disk.toString() !in info.out, "info doesn't print the folder")
    }

    @Test
    fun `init refuses a folder that already has other files`() {
        val used = Files.createDirectory(root.resolve("used"))
        Files.writeString(used.resolve("holiday.jpg"), "x")
        val refused = cli("init", dataDir = used)
        assertEquals(1, refused.code)
        assertContains(refused.err, "has files and isn't an Archive store")
        assertFailsWith<DataDirException> { DataDir.init(used) }
        assertEquals(listOf("holiday.jpg"), Durable.list(used).map { it.fileName.toString() })
    }

    @Test
    fun `info counts what the store holds and changes nothing`() {
        TestStore.start().use { store ->
            store.put(Media.pdf("counted"), AcceptedMime.PDF)
            store.stop()
            Files.delete(store.dir.resolve("trash"))
            val before = store.names("")
            val info = cli("info", dataDir = store.dir)
            assertContains(info.out, "Files: 1")
            assertContains(info.out, "Playable copies: not-needed 1")
            assertContains(info.out, "Uploads: completed 1")
            assertEquals(before, store.names(""), "no layout folder made")
        }
    }

    @Test
    fun `commands - usage without one, help, an unknown one, and a missing folder`() {
        assertEquals(2, cli().code)
        assertContains(cli().out, "Usage:")
        assertEquals(0, cli("help").code)
        assertEquals(2, cli("serve", "now").code)
        assertEquals(2, cli("format").code)
        val missing = cli("info", dataDir = root.resolve("nowhere"))
        assertEquals(1, missing.code)
        assertContains(missing.err, "doesn't exist")
        assertTrue(!Files.exists(root.resolve("nowhere")))
    }

    @Test
    fun `the store refuses to serve a folder init didn't make, and serves one it did on loopback`(output: CapturedOutput) {
        val empty = Files.createDirectory(root.resolve("empty"))
        val refused = assertFailsWith<Exception> { TestStore.start(dir = empty) }
        assertTrue(generateSequence<Throwable>(refused) { it.cause }.any { it is DataDirException }, refused.toString())
        assertEquals(emptyList(), Durable.list(empty), "nothing was written into it")
        val unmounted = root.resolve("unmounted").resolve("archive")
        val missing = assertFailsWith<Exception> { TestStore.start(dir = unmounted) }
        assertTrue(generateSequence<Throwable>(missing) { it.cause }.any { it is DataDirException }, missing.toString())
        assertFalse(Files.exists(root.resolve("unmounted")), "an absolute ARCHIVE_STORE_DATA_DIR is never made at start")

        DataDir.init(empty)
        TestStore.start(dir = empty).use { store ->
            assertEquals("""{"status":"ok"}""", store.http.get("/health").text)
        }
        assertContains(output.out, "Archive store: ")
    }
}
