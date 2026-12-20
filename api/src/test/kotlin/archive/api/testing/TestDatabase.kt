package archive.api.testing

import archive.api.config.DatabaseUrl
import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtensionContext
import java.security.SecureRandom
import java.sql.DriverManager
import java.util.HexFormat

/**
 * Postgres for tests: ARCHIVE_TEST_DATABASE_URL (postgres://...) names a
 * throwaway server (scripts/verify.sh starts one; CI has a service). Each
 * caller of fresh() gets its own new database on it, dropped when the JVM
 * ends. Tests never read DATABASE_URL, so they can't reach a real database.
 */
object TestDatabase {
    const val URL_ENV = "ARCHIVE_TEST_DATABASE_URL"

    private val created = mutableListOf<String>()
    private val random = SecureRandom()

    val adminUrl: String? get() = System.getenv(URL_ENV)?.trim()?.ifEmpty { null }

    /** A new, empty database's postgres:// URL. */
    @Synchronized
    fun fresh(): String {
        val admin = adminUrl ?: error("$URL_ENV is not set")
        val name = "archive_test_" + HexFormat.of().formatHex(ByteArray(6).also(random::nextBytes))
        connect(admin).use { it.createStatement().execute("create database $name") }
        if (created.isEmpty()) {
            Runtime.getRuntime().addShutdownHook(Thread { dropAll(admin) })
        }
        created += name
        return replaceDatabase(admin, name)
    }

    fun connect(url: String) = DatabaseUrl.parse(url).let { DriverManager.getConnection(it.jdbcUrl, it.user, it.password) }

    private fun replaceDatabase(url: String, name: String): String {
        val query = url.substringAfter('?', "")
        val base = url.substringBefore('?')
        val authority = base.substringBeforeLast('/')
        return "$authority/$name" + if (query.isEmpty()) "" else "?$query"
    }

    @Synchronized
    private fun dropAll(admin: String) {
        try {
            connect(admin).use { connection ->
                for (name in created) {
                    connection.createStatement().execute("drop database if exists $name with (force)")
                }
            }
        } catch (_: Exception) {
            // The throwaway server goes away anyway.
        }
    }
}

/**
 * Put on test classes that need Postgres. Without ARCHIVE_TEST_DATABASE_URL
 * they are skipped locally (with this message) and fail in CI.
 */
class RequiresDatabase : ExecutionCondition {
    override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult {
        if (TestDatabase.adminUrl != null) {
            return ConditionEvaluationResult.enabled("${TestDatabase.URL_ENV} is set")
        }
        if (System.getenv("GITHUB_ACTIONS") == "true") {
            throw IllegalStateException("${TestDatabase.URL_ENV} must be set in CI; database tests never skip there.")
        }
        return ConditionEvaluationResult.disabled(
            "${TestDatabase.URL_ENV} is not set, so database tests are skipped. scripts/verify.sh starts a throwaway Postgres for them.",
        )
    }
}
