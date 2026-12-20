package archive.api.testing

import archive.openapi.OpenApiSpec
import archive.openapi.SpecClient
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.logging.LogLevel
import org.springframework.boot.logging.LoggingSystem
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.URI

/**
 * Base for HTTP tests: the real api on a random 127.0.0.1 port, against its
 * own fresh Postgres database, called through a client that holds every
 * exchange to openapi/api.yaml. Requests pick their account with
 * TestAccounts.headers(...). Classes with the same setup share one app (and
 * so one database): make your own folders and don't count global rows.
 * The shell's sign-in and key settings are blanked; a test sets its own.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "HOST=127.0.0.1",
        "ARCHIVE_WEB_ORIGINS=${TestAccounts.WEB_ORIGIN}",
        "ARCHIVE_DEV_ACCOUNT=",
        "ARCHIVE_OIDC_ISSUER=",
        "ARCHIVE_OIDC_CLIENT_ID=",
        "ARCHIVE_OIDC_CLIENT_SECRET=",
        "ARCHIVE_OIDC_REDIRECT_URL=",
        "ARCHIVE_SESSION_SECRET=",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
        "ARCHIVE_GRANT_PUBLIC_KEY=",
    ],
)
@ExtendWith(RequiresDatabase::class)
@Import(TestAccountsConfig::class)
abstract class ApiHttpTest {
    @LocalServerPort
    var port: Int = 0

    val http: SpecClient by lazy { SpecClient(OpenApiSpec.api, URI("http://127.0.0.1:$port")) }

    companion object {
        /** The headers every answer has (docs/architecture.md, The api), by lower-case name. */
        val EVERY_ANSWER = mapOf(
            "content-security-policy" to "default-src 'none'; frame-ancestors 'none'",
            "x-content-type-options" to "nosniff",
            "referrer-policy" to "no-referrer",
            "cross-origin-resource-policy" to "same-origin",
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
            val logging = LoggingSystem.get(ApiHttpTest::class.java.classLoader)
            val before = loggers.associateWith { logging.getLoggerConfiguration(it)?.configuredLevel }
            loggers.forEach { logging.setLogLevel(it, LogLevel.DEBUG) }
            try {
                block()
            } finally {
                before.forEach(logging::setLogLevel)
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("DATABASE_URL") { TestDatabase.fresh() }
        }
    }
}
