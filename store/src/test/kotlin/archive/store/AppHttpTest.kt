package archive.store

import archive.openapi.LongChunkedBody
import archive.openapi.RawRequests
import archive.store.testing.StoreHttpTest
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.tomcat.TomcatWebServer
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.web.filter.FormContentFilter
import org.springframework.web.multipart.MultipartResolver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The store's shell: what holds for every route, before any grant is checked. */
@ExtendWith(OutputCaptureExtension::class)
class AppHttpTest : StoreHttpTest() {
    @Autowired
    lateinit var context: ServletWebServerApplicationContext

    @Test
    fun `a form body sent with no grant is refused before anything reads it`() {
        val form = mapOf("Content-Type" to "application/x-www-form-urlencoded")
        val upload = "/uploads/00000000-0000-4000-8000-000000000001"
        for ((method, path) in listOf("PATCH" to upload, "DELETE" to upload, "PUT" to upload, "POST" to "$upload/complete")) {
            val result = LongChunkedBody.send(port, method, path, form)
            assertFalse(result.finished, "$method $path: the store read the whole ${result.sent} bytes")
            assertTrue(result.status in 400..499, "$method $path answered ${result.status}")
        }
    }

    @Test
    fun `nothing parses forms or multipart bodies, and there is no built-in user`() {
        assertTrue(context.getBeansOfType(FormContentFilter::class.java).isEmpty())
        assertTrue(context.getBeansOfType(MultipartResolver::class.java).isEmpty())
        assertTrue(context.getBeansOfType(UserDetailsService::class.java).isEmpty())
        assertEquals(64 * 1024, (context.webServer as TomcatWebServer).tomcat.connector.maxPostSize)
    }

    @Test
    fun `only the spec's methods get through, so renditions take no HEAD`() {
        val path = "/blobs/0123456789abcdef0123456789abcdef/original"
        assertEquals(401, http.raw("GET", path).status, "GET reaches the route, which wants a grant")
        val head = http.raw("HEAD", path)
        assertEquals(404, head.status)
        assertEquals("no-store", head.header("Cache-Control"))
    }

    @Test
    fun `Tomcat's own refusals are 4xx, never its 501 or 505, and carry the headers every answer has`() {
        val every = EVERY_ANSWER
        val health = RawRequests.send(port, RawRequests.get("/health"))
        assertEquals(200, health.status)
        assertEquals(every, health.headers.filterKeys { it in every })
        for ((what, request) in RawRequests.earlyRefusals("/blobs")) {
            val answer = RawRequests.send(port, request)
            assertTrue(answer.status in 400..499, "$what answered ${answer.status}")
            assertTrue(answer.body.startsWith("""{"error":{"code":"""), "$what: ${answer.body}")
            assertEquals(every, answer.headers.filterKeys { it in every }, what)
        }
    }

    @Test
    fun `a path the rules let through but no route serves is a 404 and isn't logged, also with Spring at DEBUG`(output: CapturedOutput) {
        // GET /blobs/*/* lets a trailing slash through; no route takes an empty rendition, and no grant is read.
        atInfoThenDebug("org.springframework") {
            for (path in listOf("/blobs/pathmark/", "/blobs/0123456789abcdef0123456789abcdef/")) {
                val answer = RawRequests.send(port, RawRequests.get(path))
                assertEquals(404, answer.status, "$path: $answer")
                assertEquals("""{"error":{"code":"no_route","message":"Not found."}}""", answer.body, path)
            }
        }
        for (logged in listOf("pathmark", "0123456789abcdef0123456789abcdef")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `OPTIONS star, which Tomcat answers itself, says only which methods there are`() {
        val answer = RawRequests.send(port, "OPTIONS * HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertEquals(200, answer.status)
        assertEquals("", answer.body)
        assertEquals("GET, HEAD, POST, PUT, DELETE, OPTIONS", answer.headers["allow"])
        assertTrue(answer.headers.keys.all { it in setOf("allow", "content-length", "date", "connection") }, answer.headers.toString())
    }
}
