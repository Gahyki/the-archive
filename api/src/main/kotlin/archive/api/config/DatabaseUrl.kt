package archive.api.config

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * A postgres:// URL (as Neon and the local container give it) turned into what the JDBC driver takes.
 * Off loopback it always checks the server's certificate (sslmode=verify-full, the JDK's trust store),
 * set in the URL, since the URL's parameters win over the data source's.
 */
data class DatabaseUrl(val jdbcUrl: String, val user: String?, val password: String?) {
    override fun toString(): String = "DatabaseUrl(<hidden>)"

    companion object {
        private val TLS_MODES = setOf("require", "verify-ca", "verify-full")

        /** pgjdbc takes these from the query over the URL's own host, port and database. */
        private val TARGETS = setOf("HOST", "PORT", "DBNAME", "SERVICE")

        /** Messages never repeat the URL: it carries the password. */
        fun parse(text: String): DatabaseUrl {
            val trimmed = text.trim()
            if (trimmed.startsWith("jdbc:postgresql://")) {
                return DatabaseUrl(trimmed, null, null)
            }
            val uri = runCatching { URI(trimmed) }.getOrNull()
            require(uri != null && (uri.scheme == "postgres" || uri.scheme == "postgresql") && uri.host != null) {
                "DATABASE_URL must be a postgres:// URL."
            }
            val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }
                .map { it.substringBefore('=') to it.substringAfter('=', "") }
            require(params.none { (name, _) -> name.uppercase().removePrefix("PG") in TARGETS }) {
                "DATABASE_URL must give the host, port and database before the ?, not as parameters."
            }
            val query = if (EnvValues.isLoopbackHost(uri.host)) uri.rawQuery else verifiedTls(params)
            val port = if (uri.port == -1) "" else ":${uri.port}"
            val userInfo = uri.rawUserInfo?.split(':', limit = 2)
            return DatabaseUrl(
                jdbcUrl = "jdbc:postgresql://${uri.host}$port${uri.rawPath.orEmpty()}${query?.let { "?$it" }.orEmpty()}",
                user = userInfo?.getOrNull(0)?.let(::decode),
                password = userInfo?.getOrNull(1)?.let(::decode),
            )
        }

        private fun verifiedTls(params: List<Pair<String, String>>): String {
            val modes = params.filter { it.first == "sslmode" }.map { it.second }
            require(modes.isNotEmpty() && modes.all { it in TLS_MODES }) {
                "DATABASE_URL must set sslmode=require, verify-ca or verify-full for a database that isn't on loopback."
            }
            val kept = params.filter { it.first != "sslmode" && it.first != "sslfactory" }
                .map { (name, value) -> (if (name == "channel_binding") "channelBinding" else name) to value }
            val tls = listOf("sslmode" to "verify-full", "sslfactory" to DbHints.SSL_FACTORY)
            return (kept + tls).joinToString("&") { (name, value) -> "$name=$value" }
        }

        private fun decode(part: String): String = URLDecoder.decode(part.replace("+", "%2B"), StandardCharsets.UTF_8)
    }
}
