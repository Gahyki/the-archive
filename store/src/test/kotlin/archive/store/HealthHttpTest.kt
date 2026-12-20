package archive.store

import archive.store.config.StoreConfig
import archive.store.testing.StoreHttpTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.tomcat.TomcatWebServer
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HealthHttpTest : StoreHttpTest() {
    @Autowired
    lateinit var context: ServletWebServerApplicationContext

    @Autowired
    lateinit var config: StoreConfig

    @Test
    fun `health is exactly ok, sandboxed, uncached, and says nothing else`() {
        val response = http.get("/health")
        assertEquals(200, response.status)
        assertEquals("""{"status":"ok"}""", response.text)
        assertEquals("default-src 'none'; frame-ancestors 'none'; sandbox", response.header("Content-Security-Policy"))
        assertEquals("no-store", response.header("Cache-Control"))
        assertEquals("nosniff", response.header("X-Content-Type-Options"))
        assertEquals("no-referrer", response.header("Referrer-Policy"))
        assertEquals("cross-origin", response.header("Cross-Origin-Resource-Policy"))
        assertNull(response.header("Server"))
        assertNull(response.header("X-Powered-By"))
        assertNull(response.header("Set-Cookie"))
        assertNoLeak(response, "GET /health")
    }

    @Test
    fun `unknown paths and methods answer a generic JSON 404`() {
        for ((method, path) in listOf("GET" to "/", "GET" to "/nothing", "POST" to "/health", "PUT" to "/blobs/x")) {
            val response = http.raw(method, path)
            assertEquals(404, response.status, "$method $path")
            assertEquals("""{"error":{"code":"no_route","message":"Not found."}}""", response.text, "$method $path")
            assertNoLeak(response, "$method $path")
        }
        val traversal = http.raw("GET", "/blobs/../../etc/passwd")
        assertEquals(400, traversal.status)
        assertEquals("""{"error":{"code":"invalid_request","message":"Check what you sent."}}""", traversal.text)
        assertEquals("application/json", traversal.header("Content-Type")?.substringBefore(';'))
    }

    @Test
    fun `CORS answers only the web app's origin, without credentials`() {
        val allowed = http.raw("GET", "/health", headers = mapOf("Origin" to WEB_ORIGIN))
        assertEquals(WEB_ORIGIN, allowed.header("Access-Control-Allow-Origin"))
        assertTrue("Upload-Offset" in allowed.header("Access-Control-Expose-Headers").orEmpty())
        assertNull(allowed.header("Access-Control-Allow-Credentials"))
        val preflight = http.raw(
            "OPTIONS",
            "/uploads/00000000-0000-4000-8000-000000000001",
            headers = mapOf("Origin" to WEB_ORIGIN, "Access-Control-Request-Method" to "PATCH", "Access-Control-Request-Headers" to "authorization,upload-offset"),
        )
        assertEquals(200, preflight.status)
        assertTrue("PATCH" in preflight.header("Access-Control-Allow-Methods").orEmpty())
    }

    @Test
    fun `another origin gets the answer without CORS headers, and its preflight an ApiError`() {
        val other = http.get("/health", mapOf("Origin" to "https://elsewhere.example"))
        assertEquals(200, other.status)
        assertEquals("""{"status":"ok"}""", other.text)
        assertNull(other.header("Access-Control-Allow-Origin"))
        assertTrue("Origin" in other.headerValues("Vary").joinToString())
        val refusals = listOf(
            mapOf("Origin" to "https://elsewhere.example", "Access-Control-Request-Method" to "PATCH"),
            mapOf("Origin" to WEB_ORIGIN, "Access-Control-Request-Method" to "PUT"),
            mapOf("Origin" to WEB_ORIGIN, "Access-Control-Request-Method" to "PATCH", "Access-Control-Request-Headers" to "x-other"),
        )
        for (headers in refusals) {
            val refused = http.raw("OPTIONS", "/uploads/00000000-0000-4000-8000-000000000001", headers = headers)
            assertEquals(403, refused.status, headers.toString())
            assertEquals("""{"error":{"code":"origin_refused","message":"This origin may not call the store."}}""", refused.text)
            assertEquals("no-store", refused.header("Cache-Control"))
            assertNull(refused.header("Access-Control-Allow-Origin"))
            assertNoLeak(refused, "a refused preflight")
        }
    }

    @Test
    fun `the listener is bound to loopback only`() {
        assertEquals("127.0.0.1", config.host)
        val address = (context.webServer as TomcatWebServer).tomcat.connector.getProperty("address") as InetAddress
        assertTrue(address.isLoopbackAddress, address.toString())
    }
}
