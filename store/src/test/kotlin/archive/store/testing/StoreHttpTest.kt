package archive.store.testing

import archive.openapi.OpenApiSpec
import archive.openapi.SpecClient
import archive.openapi.SpecResponse
import archive.store.disk.DataDir
import org.springframework.boot.logging.LogLevel
import org.springframework.boot.logging.LoggingSystem
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.test.assertFalse

/**
 * Base for store HTTP tests: the real store on a random 127.0.0.1 port, with
 * a fresh data dir in the system temp dir whose name carries a random marker,
 * called through a client that holds every exchange to openapi/store.yaml.
 * Grants are checked by the store's own verifier; a test that wants
 * TestGrants imports TestGrantsConfiguration.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "HOST=127.0.0.1",
        "ARCHIVE_WEB_ORIGINS=${StoreHttpTest.WEB_ORIGIN}",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
        "ARCHIVE_GRANT_PUBLIC_KEY=",
    ],
)
abstract class StoreHttpTest {
    @LocalServerPort
    var port: Int = 0

    val http: SpecClient by lazy { SpecClient(OpenApiSpec.store, URI("http://127.0.0.1:$port")) }

    /** Fails when a response says anything about where the store keeps its files or what machine it runs on. */
    fun assertNoLeak(response: SpecResponse, what: String = "") {
        val text = buildString {
            append(response.text)
            for ((name, values) in response.headers) {
                append('\n').append(name).append(": ").append(values.joinToString())
            }
        }
        for (secret in Leaks.secrets) {
            assertFalse(text.contains(secret, ignoreCase = true), "$what leaks \"$secret\": $text")
        }
    }

    companion object {
        const val WEB_ORIGIN = "http://127.0.0.1:4300"

        /** The headers every answer has (docs/architecture.md, The store), by lower-case name. */
        val EVERY_ANSWER = mapOf(
            "content-security-policy" to "default-src 'none'; frame-ancestors 'none'; sandbox",
            "x-content-type-options" to "nosniff",
            "referrer-policy" to "no-referrer",
            "cross-origin-resource-policy" to "cross-origin",
            "x-frame-options" to "DENY",
            "cache-control" to "no-store",
        )

        /** Runs block with logger at its own level (INFO), then again at DEBUG. */
        fun atInfoThenDebug(logger: String, block: () -> Unit) {
            block()
            atDebug(logger, block = block)
        }

        /** Runs block with each of loggers at DEBUG, then puts their levels back. */
        fun atDebug(vararg loggers: String, block: () -> Unit) {
            val logging = LoggingSystem.get(StoreHttpTest::class.java.classLoader)
            val before = loggers.associateWith { logging.getLoggerConfiguration(it)?.configuredLevel }
            loggers.forEach { logging.setLogLevel(it, LogLevel.DEBUG) }
            try {
                block()
            } finally {
                before.forEach(logging::setLogLevel)
            }
        }

        val marker: String = "leakcheck" + HexFormat.of().formatHex(ByteArray(8).also(SecureRandom()::nextBytes))
        val dataDir: Path by lazy { Files.createTempDirectory(marker).toAbsolutePath().also { DataDir.init(it) } }

        @JvmStatic
        @DynamicPropertySource
        fun dataDir(registry: DynamicPropertyRegistry) {
            registry.add("ARCHIVE_STORE_DATA_DIR") { dataDir.toString() }
        }
    }
}

/** What must never appear in an answer: the data dir, the machine's names, the server's internals. */
object Leaks {
    val secrets: List<String> by lazy {
        val machine = listOfNotNull(
            System.getProperty("user.name"),
            System.getProperty("user.home"),
            runCatching { InetAddress.getLocalHost().hostName }.getOrNull(),
            System.getProperty("java.io.tmpdir")?.trimEnd('/', '\\')?.takeIf { it.length > 4 },
        ).filter { it.length >= 4 }
        listOf(StoreHttpTest.marker, StoreHttpTest.dataDir.toString()) + machine +
            listOf("Tomcat", "Apache", "Spring", "Exception", "at java.", "at org.", "kotlin.")
    }
}
