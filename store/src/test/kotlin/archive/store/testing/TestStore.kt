package archive.store.testing

import archive.openapi.OpenApiSpec
import archive.openapi.RequestCheck
import archive.openapi.SpecClient
import archive.openapi.SpecResponse
import archive.store.ArchiveStore
import archive.store.contract.AcceptedMime
import archive.store.contract.BlobInfo
import archive.store.contract.RenditionName
import archive.store.derivatives.Transcoder
import archive.store.disk.DataDir
import archive.store.disk.Durable
import archive.store.disk.Syncs
import archive.store.grants.GrantVerifier
import archive.store.service.DiskSpace
import archive.store.service.Store
import archive.store.service.StoreTuning
import org.springframework.beans.factory.config.BeanDefinitionCustomizer
import org.springframework.boot.SpringApplication
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.MapPropertySource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import java.util.function.Supplier
import kotlin.test.assertEquals

/**
 * The real store app on a random 127.0.0.1 port over its own data dir in the
 * system temp dir, with test grants and the parts tests swap (transcoder,
 * clock, free disk, timings, flushes). Every exchange through http is held
 * to openapi/store.yaml. restart() stops it and starts it again on the same
 * data dir.
 */
class TestStore private constructor(val dir: Path, val options: Options, private val context: ConfigurableApplicationContext) : AutoCloseable {
    data class Options(
        val env: Map<String, String> = emptyMap(),
        val transcoder: Transcoder = Transcoder.Missing,
        val clock: Clock? = null,
        val diskSpace: DiskSpace? = null,
        val tuning: StoreTuning? = null,
        val syncs: Syncs? = null,
    )

    val port: Int = (context as ServletWebServerApplicationContext).webServer!!.port
    val http = SpecClient(OpenApiSpec.store, URI("http://127.0.0.1:$port"))
    val store: Store = context.getBean(Store::class.java)
    private var stopped = false

    fun stop() {
        if (!stopped) {
            stopped = true
            context.close()
        }
    }

    fun restart(change: (Options) -> Options = { it }): TestStore {
        stop()
        return start(change(options), dir)
    }

    override fun close() {
        stop()
        Durable.deleteTree(dir)
    }

    // --- requests ---

    fun bearer(token: String) = mapOf("Authorization" to "Bearer $token")

    fun head(uploadId: String, token: String): SpecResponse = http.head("/uploads/$uploadId", bearer(token))

    fun sendChunk(uploadId: String, token: String, offset: Long, bytes: ByteArray, check: RequestCheck = RequestCheck.VALID): SpecResponse =
        http.send("PATCH", "/uploads/$uploadId", bytes, CHUNK, bearer(token) + ("Upload-Offset" to "$offset"), check)

    fun abort(uploadId: String, token: String): SpecResponse = http.delete("/uploads/$uploadId", bearer(token))

    fun complete(uploadId: String): SpecResponse = http.post("/uploads/$uploadId/complete", headers = bearer(TestGrants.complete(uploadId)))

    /** Sends every byte in chunks; returns the upload id. Fails on any refusal. */
    fun upload(bytes: ByteArray, mime: AcceptedMime, uploadId: String = newId(), folderId: String = newId(), chunkBytes: Int = 64 * 1024): String {
        val token = TestGrants.upload(uploadId, folderId, bytes.size.toLong(), mime.wire)
        var offset = 0
        do {
            val end = minOf(bytes.size, offset + chunkBytes)
            val response = sendChunk(uploadId, token, offset.toLong(), bytes.copyOfRange(offset, end))
            assertEquals(204, response.status, "chunk at $offset: $response")
            offset = end
        } while (offset < bytes.size)
        return uploadId
    }

    /** Uploads and completes; returns the new blob. */
    fun put(bytes: ByteArray, mime: AcceptedMime): BlobInfo {
        val response = complete(upload(bytes, mime))
        assertEquals(200, response.status, response.toString())
        return blobInfo(response)
    }

    fun info(blobId: String): BlobInfo {
        val response = http.get("/blobs/$blobId", bearer(TestGrants.view(blobId)))
        assertEquals(200, response.status, response.toString())
        return blobInfo(response)
    }

    fun rendition(blobId: String, name: String, token: String, extra: String = "", headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID): SpecResponse =
        http.send("GET", "/blobs/$blobId/$name?grant=${URLEncoder.encode(token, StandardCharsets.UTF_8)}$extra", headers = headers, check = check)

    fun rendition(blobId: String, name: RenditionName, filename: String = "file"): SpecResponse =
        rendition(blobId, name.wire, TestGrants.view(blobId, filename))

    fun delete(blobId: String, token: String = TestGrants.delete(blobId)): SpecResponse = http.delete("/blobs/$blobId", bearer(token))

    // --- the data dir ---

    fun blobDir(blobId: String): Path = dir.resolve("blobs").resolve(blobId.substring(0, 2)).resolve(blobId)

    fun stored(blobId: String): JsonNode = JSON.readTree(Files.readAllBytes(blobDir(blobId).resolve("info.json")))

    fun names(relative: String): List<String> = Durable.list(dir.resolve(relative)).map { it.fileName.toString() }.sorted()

    companion object {
        const val WEB_ORIGIN = "http://127.0.0.1:4300"
        const val CHUNK = "application/offset+octet-stream"
        val JSON: JsonMapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

        fun newId(): String = UUID.randomUUID().toString()

        fun blobInfo(response: SpecResponse): BlobInfo = JSON.readValue(response.text, BlobInfo::class.java)

        /** A fresh, initialized data dir in the system temp dir. */
        fun makeDataDir(): Path = Files.createTempDirectory("archive-store-test-").also { DataDir.init(it) }

        fun start(options: Options = Options(), dir: Path = makeDataDir()): TestStore {
            val properties = mapOf(
                "server.port" to "0",
                "HOST" to "127.0.0.1",
                "ARCHIVE_STORE_DATA_DIR" to dir.toString(),
                "ARCHIVE_WEB_ORIGINS" to WEB_ORIGIN,
                "ARCHIVE_STORE_MAX_FILE_BYTES" to "",
                "ARCHIVE_STORE_QUOTA_BYTES" to "",
                "FFMPEG_PATH" to "",
                "ARCHIVE_GRANT_PRIVATE_KEY" to "",
                "ARCHIVE_GRANT_PUBLIC_KEY" to "",
            ) + options.env
            val app = SpringApplication(ArchiveStore::class.java)
            app.setAddCommandLineProperties(false)
            app.addInitializers(
                ApplicationContextInitializer<ConfigurableApplicationContext> { context ->
                    context.environment.propertySources.addFirst(MapPropertySource("test-store", properties))
                    val beans = context as GenericApplicationContext
                    fun <T : Any> primary(name: String, type: Class<T>, value: T) =
                        beans.registerBean(name, type, Supplier { value }, BeanDefinitionCustomizer { it.isPrimary = true })
                    primary("testGrantVerifier", GrantVerifier::class.java, TestGrantVerifier())
                    primary("testTranscoder", Transcoder::class.java, options.transcoder)
                    options.clock?.let { primary("testClock", Clock::class.java, it) }
                    options.diskSpace?.let { primary("testDiskSpace", DiskSpace::class.java, it) }
                    options.tuning?.let { primary("testTuning", StoreTuning::class.java, it) }
                    options.syncs?.let { primary("testSyncs", Syncs::class.java, it) }
                },
            )
            return TestStore(dir, options, app.run())
        }
    }
}
