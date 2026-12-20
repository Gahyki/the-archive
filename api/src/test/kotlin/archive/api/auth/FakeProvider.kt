package archive.api.auth

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * An OpenID Connect provider on 127.0.0.1 for the client's tests, shaped like
 * TheWeb's: discovery, keys, token, userinfo and revoke under <origin>/api/oauth2.
 * Every request is recorded; any path's answer can be replaced with on().
 * A request asking for an h2c Upgrade is never answered, as Vite's preview does.
 */
class FakeProvider : AutoCloseable {
    class Seen(val method: String, val path: String, val protocol: String, val headers: Headers, val body: String)

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val handlers = ConcurrentHashMap<String, (HttpExchange, Seen) -> Unit>()
    private val closed = CountDownLatch(1)
    private val threads = Executors.newVirtualThreadPerTaskExecutor()
    private val issued = AtomicInteger()

    val origin = "http://127.0.0.1:${server.address.port}"
    val issuer = "$origin/api/oauth2"
    val seen = CopyOnWriteArrayList<Seen>()

    @Volatile
    var discovery: Map<String, Any?> = emptyMap()

    @Volatile
    var keys: List<Map<String, Any>> = emptyList()

    @Volatile
    var idTokenClaims: Map<String, Any?> = emptyMap()

    @Volatile
    var userinfo: Map<String, Any?> = emptyMap()

    init {
        reset()
        server.createContext("/") { exchange ->
            exchange.use {
                val body = exchange.requestBody.readAllBytes().decodeToString()
                val request = Seen(exchange.requestMethod, exchange.requestURI.rawPath, exchange.protocol, exchange.requestHeaders, body)
                seen += request
                if (exchange.requestHeaders.containsKey("Upgrade")) {
                    closed.await(30, TimeUnit.SECONDS)
                    return@use
                }
                val handler = handlers[request.path] ?: { _, _ -> answer(exchange, 404, mapOf("error" to "not_found")) }
                handler(exchange, request)
            }
        }
        server.executor = threads
        server.start()
    }

    /** Back to TheWeb's answers, with nothing seen. Tokens keep counting up, so none is issued twice. */
    fun reset() {
        discovery = mapOf(
            "issuer" to issuer,
            "authorization_endpoint" to "$issuer/authorize",
            "token_endpoint" to "$issuer/token",
            "userinfo_endpoint" to "$issuer/userinfo",
            "jwks_uri" to "$issuer/jwks",
            "revocation_endpoint" to "$issuer/revoke",
            "response_types_supported" to listOf("code"),
            "id_token_signing_alg_values_supported" to listOf("RS256"),
        )
        keys = listOf(OidcFixtures.jwk(OidcFixtures.key.public as RSAPublicKey))
        idTokenClaims = OidcFixtures.claims(issuer)
        userinfo = mapOf("sub" to OidcFixtures.SUB, "email" to "premium@example.com", "email_verified" to true, "role" to "premium")
        handlers.clear()
        seen.clear()
        on(DISCOVERY) { exchange, _ -> answer(exchange, 200, discovery) }
        on(KEYS) { exchange, _ -> answer(exchange, 200, mapOf("keys" to keys)) }
        on(TOKEN) { exchange, request ->
            val n = issued.incrementAndGet()
            val tokens = mapOf(
                "access_token" to "fake-access-token-$n",
                "token_type" to "Bearer",
                "expires_in" to 600,
                "refresh_token" to "fake-refresh-token-$n",
                "scope" to "openid email",
            )
            val grant = form(request.body)["grant_type"]
            answer(exchange, 200, if (grant == "authorization_code") tokens + ("id_token" to OidcFixtures.signed(idTokenClaims)) else tokens)
        }
        on(USERINFO) { exchange, _ -> answer(exchange, 200, userinfo) }
        on(REVOKE) { exchange, _ -> answer(exchange, 200, null) }
    }

    fun on(path: String, handler: (HttpExchange, Seen) -> Unit) {
        handlers[path] = handler
    }

    fun count(path: String): Int = seen.count { it.path == path }

    fun last(path: String): Seen = seen.last { it.path == path }

    override fun close() {
        closed.countDown()
        server.stop(0)
        threads.shutdownNow()
    }

    companion object {
        const val DISCOVERY = "/api/oauth2/.well-known/openid-configuration"
        const val KEYS = "/api/oauth2/jwks"
        const val TOKEN = "/api/oauth2/token"
        const val USERINFO = "/api/oauth2/userinfo"
        const val REVOKE = "/api/oauth2/revoke"

        private val json = JsonMapper.builder().build()

        /** body: JSON for a Map or List, as it is for a String, nothing for null. */
        fun answer(exchange: HttpExchange, status: Int, body: Any?, type: String = "application/json") {
            val bytes = when (body) {
                null -> ByteArray(0)
                is String -> body.toByteArray()
                else -> json.writeValueAsBytes(body)
            }
            exchange.responseHeaders.add("Content-Type", type)
            try {
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                exchange.responseBody.write(bytes)
            } catch (_: IOException) {
            }
        }

        /** A form body, as TheWeb reads it: names and values form-url-decoded. */
        fun form(body: String): Map<String, String> = body.split('&').filter { it.isNotEmpty() }.associate {
            val (name, value) = (it.split('=', limit = 2) + "").take(2)
            URLDecoder.decode(name, Charsets.UTF_8) to URLDecoder.decode(value, Charsets.UTF_8)
        }
    }
}
