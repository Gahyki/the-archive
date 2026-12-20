package archive.store

import archive.store.config.Env
import archive.store.config.StoreConfig
import archive.store.contract.StoreLimits
import archive.store.testing.TestStore
import tools.jackson.databind.JsonNode
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigTest {
    private val cwd = Files.createTempDirectory("archive-store-config").toAbsolutePath()

    private fun config(vararg values: Pair<String, String>) = StoreConfig.from(mapOf(*values)::get, cwd)

    @Test
    fun `defaults - loopback, data store under the working dir, 5 GiB per file, 250 GiB in all`() {
        val config = config()
        assertEquals("127.0.0.1", config.host)
        assertEquals(4302, config.port)
        assertEquals(cwd.resolve("data").resolve("store"), config.dataDir)
        assertEquals(StoreLimits.DEFAULT_MAX_FILE_BYTES, config.maxFileBytes)
        assertEquals(StoreLimits.DEFAULT_QUOTA_BYTES, config.quotaBytes)
        assertEquals(listOf("http://127.0.0.1:4300", "http://localhost:4300"), config.webOrigins)
        assertNull(config.ffmpegPath)
    }

    @Test
    fun `reads the caps, the data dir and the ffmpeg path`() {
        val elsewhere = Files.createTempDirectory("archive-store-elsewhere").toAbsolutePath()
        val config = config(
            "ARCHIVE_STORE_DATA_DIR" to elsewhere.toString(),
            "ARCHIVE_STORE_MAX_FILE_BYTES" to "1000",
            "ARCHIVE_STORE_QUOTA_BYTES" to "5000",
            "FFMPEG_PATH" to elsewhere.resolve("ffmpeg").toString(),
            "HOST" to "",
        )
        assertEquals(elsewhere, config.dataDir)
        assertEquals(1000, config.maxFileBytes)
        assertEquals(5000, config.quotaBytes)
        assertEquals(elsewhere.resolve("ffmpeg").toString(), config.ffmpegPath)
        assertEquals("127.0.0.1", config.host)
        assertEquals(cwd.resolve("blobs"), config("ARCHIVE_STORE_DATA_DIR" to "blobs").dataDir)
    }

    @Test
    fun `a missing data dir may be made only for the default or a relative path inside the working dir`() {
        assertTrue(config().mayCreateDataDir)
        assertTrue(config("ARCHIVE_STORE_DATA_DIR" to "test-results/store-data").mayCreateDataDir)
        assertFalse(config("ARCHIVE_STORE_DATA_DIR" to cwd.resolve("inside").toString()).mayCreateDataDir, "absolute, even inside")
        assertFalse(config("ARCHIVE_STORE_DATA_DIR" to "../elsewhere").mayCreateDataDir)
        assertFalse(config("ARCHIVE_STORE_DATA_DIR" to ".").mayCreateDataDir)
        val root = cwd.root
        val fromRoot = StoreConfig.from(mapOf("ARCHIVE_STORE_DATA_DIR" to root.resolve("mnt").resolve("d").resolve("archive").toString())::get, root)
        assertFalse(fromRoot.mayCreateDataDir, "a service started in / with a disk path")
    }

    @Test
    fun `bad values stop start-up, and the config never prints the data dir`() {
        for ((name, value) in listOf(
            "ARCHIVE_STORE_PORT" to "0",
            "ARCHIVE_STORE_QUOTA_BYTES" to "-1",
            "ARCHIVE_WEB_ORIGINS" to "http://a.example/x",
            "HOST" to "nohost.invalid",
        )) {
            val error = assertFailsWith<IllegalArgumentException> { config(name to value) }
            assertTrue(name in error.message.orEmpty())
            assertFalse(value in error.message.orEmpty(), error.message)
            assertNull(error.cause)
        }
        assertFalse(cwd.toString() in config().toString())
    }

    @Test
    fun `env values follow the shared cases`() {
        val cases = TestStore.JSON.readTree(javaClass.getResource("/openapi/cases/env.json")!!.readText())
        fun value(case: JsonNode) = case.path("value").takeUnless { it.isNull }?.asString()
        fun check(case: JsonNode, expected: (JsonNode) -> Any, read: () -> Any) {
            if (case.path("refused").asBoolean()) {
                assertFailsWith<IllegalArgumentException>(case.toString()) { read() }
            } else {
                assertEquals(expected(case.path("expected")), read(), case.toString())
            }
        }
        for (case in cases.path("bindHost")) {
            check(case, { it.asString() }) { Env.bindHost(value(case)) }
        }
        for (case in cases.path("port")) {
            check(case, { it.asInt() }) { Env.port(value(case), "X_PORT", case.path("fallback").asInt()) }
        }
        for (case in cases.path("long")) {
            check(case, { it.asLong() }) { Env.long(value(case), "X_BYTES", case.path("fallback").asLong(), case.path("minimum").asLong()) }
        }
        for (case in cases.path("origins")) {
            check(case, { node -> node.toList().map { it.asString() } }) { Env.origins(value(case), "X_ORIGINS", case.path("fallback").toList().map { it.asString() }) }
        }
    }
}
