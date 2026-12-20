package archive.store.grants

import archive.grant.GrantAction
import archive.grant.GrantFixtures
import archive.grant.GrantFixtures.BLOB_ID
import archive.grant.GrantFixtures.NOW_SECONDS
import archive.grant.GrantFixtures.OTHER_BLOB_ID
import archive.grant.GrantFixtures.OTHER_UPLOAD_ID
import archive.grant.GrantFixtures.UPLOAD_ID
import archive.grant.GrantFixtures.fields
import archive.grant.GrantFixtures.signed
import archive.grant.Grants
import archive.openapi.OpenApiSpec
import archive.openapi.SpecResponse
import archive.store.testing.StoreHttpTest
import jakarta.servlet.http.HttpServletRequest
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Import
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.net.InetAddress
import java.net.Socket
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The store with a real public key, over HTTP. Its own routes have their own
 * tests, so stand-in GET routes under /blobs/{id}/grant-check-* call RouteGrants
 * the way they do: every refusal is a generic 401 grant_refused that a
 * browser on the web app's origin can read, and that says nothing of the
 * store or its machine.
 */
@Import(GrantHttpTest.StandIn::class)
@ExtendWith(OutputCaptureExtension::class)
class GrantHttpTest : StoreHttpTest() {
    @TestConfiguration(proxyBeanMethods = false)
    @RestController
    class StandIn(private val grants: RouteGrants) {
        @GetMapping("/blobs/{id}/grant-check-upload")
        fun upload(@PathVariable id: String, request: HttpServletRequest) = ok(grants.upload(request, id))

        @GetMapping("/blobs/{id}/grant-check-complete")
        fun complete(@PathVariable id: String, request: HttpServletRequest) = ok(grants.complete(request, id))

        @GetMapping("/blobs/{id}/grant-check-info")
        fun info(@PathVariable id: String, request: HttpServletRequest) = ok(grants.blobInfo(request, id))

        @GetMapping("/blobs/{id}/grant-check-rendition")
        fun rendition(@PathVariable id: String, request: HttpServletRequest) = ok(grants.rendition(request, id))

        @GetMapping("/blobs/{id}/grant-check-delete")
        fun delete(@PathVariable id: String, request: HttpServletRequest) = ok(grants.blobDelete(request, id))

        private fun ok(claims: Any) = mapOf("status" to "ok", "grant" to claims.javaClass.simpleName)
    }

    private val now = Instant.now().epochSecond

    private fun token(action: GrantAction, iat: Long = now) =
        signed(fields(action, mapOf("iat" to iat, "exp" to iat + action.ttlSeconds)))

    private fun get(path: String, vararg headers: Pair<String, String>): SpecResponse =
        http.raw("GET", path, headers = mapOf("Origin" to WEB_ORIGIN, *headers))

    /** The request line exactly as given (java.net.URI won't send a bad escape), over HTTP/1.0 so the answer ends with the connection. */
    private fun sent(target: String, authorization: String? = null): SpecResponse {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 10_000
            val grant = authorization?.let { "Authorization: $it\r\n" } ?: ""
            val head = "GET $target HTTP/1.0\r\nHost: 127.0.0.1:$port\r\nOrigin: $WEB_ORIGIN\r\n$grant\r\n"
            socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
            val answer = socket.getInputStream().readAllBytes()
            val split = String(answer, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
            val lines = String(answer, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val headers = lines.drop(1).groupBy({ it.substringBefore(':').trim() }, { it.substringAfter(':').trim() })
            return SpecResponse(lines[0].split(' ')[1].toInt(), headers, answer.copyOfRange(split + 4, answer.size))
        }
    }

    private fun assertRefused(response: SpecResponse, message: String, what: String) {
        assertEquals(401, response.status, "$what: $response")
        assertEquals("""{"error":{"code":"grant_refused","message":"$message"}}""", response.text, what)
        assertEquals(emptyList(), OpenApiSpec.store.checkSchema("ApiError", response.text), what)
        assertEquals("application/json", response.header("Content-Type")?.substringBefore(';'), what)
        assertEquals("no-store", response.header("Cache-Control"), what)
        assertEquals(WEB_ORIGIN, response.header("Access-Control-Allow-Origin"), "$what: the app must be able to read the refusal")
        assertNoLeak(response, what)
    }

    @Test
    fun `a good grant gets through, in the header or, for renditions, the query`() {
        val view = token(GrantAction.VIEW)
        for ((path, headers) in listOf(
            "/blobs/$BLOB_ID/grant-check-info" to arrayOf("Authorization" to "Bearer $view"),
            "/blobs/$BLOB_ID/grant-check-rendition" to arrayOf("Authorization" to "Bearer $view"),
            "/blobs/$BLOB_ID/grant-check-rendition?grant=$view" to arrayOf(),
            "/blobs/$UPLOAD_ID/grant-check-upload" to arrayOf("Authorization" to "Bearer ${token(GrantAction.UPLOAD)}"),
            "/blobs/$UPLOAD_ID/grant-check-complete" to arrayOf("Authorization" to "Bearer ${token(GrantAction.COMPLETE)}"),
            "/blobs/$BLOB_ID/grant-check-delete" to arrayOf("Authorization" to "Bearer ${token(GrantAction.DELETE)}"),
        )) {
            val response = get(path, *headers)
            assertEquals(200, response.status, "$path: $response")
            assertNoLeak(response, path)
        }
    }

    @Test
    fun `every refusal is a generic 401 grant_refused`() {
        val view = token(GrantAction.VIEW)
        val ttl = GrantAction.VIEW.ttlSeconds
        val invalid = "This grant is not valid."
        val cases = listOf(
            Triple("no grant", "/blobs/$BLOB_ID/grant-check-info", arrayOf<Pair<String, String>>()) to "This request needs a grant.",
            Triple("not Bearer", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Basic $view")) to "This request needs a grant.",
            Triple("query on info", "/blobs/$BLOB_ID/grant-check-info?grant=$view", arrayOf<Pair<String, String>>()) to
                "This request needs a grant.",
            Triple("bad header, good query", "/blobs/$BLOB_ID/grant-check-rendition?grant=$view", arrayOf("Authorization" to "bearer $view")) to
                "This request needs a grant.",
            Triple("garbage", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer x.y.z")) to invalid,
            Triple("garbage in the query", "/blobs/$BLOB_ID/grant-check-rendition?grant=not-a-grant", arrayOf<Pair<String, String>>()) to invalid,
            Triple("another key", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer ${signed(fields(GrantAction.VIEW, mapOf("iat" to now, "exp" to now + ttl)), key = GrantFixtures.otherPair.private)}")) to invalid,
            Triple("expired", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer ${token(GrantAction.VIEW, now - ttl - 120)}")) to
                "This grant has expired. Ask the app for a new one.",
            Triple("issued later", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer ${token(GrantAction.VIEW, now + 600)}")) to
                "This grant was issued later than the store's clock says it is now. The PC's clock looks wrong.",
            Triple("the wrong action", "/blobs/$BLOB_ID/grant-check-delete", arrayOf("Authorization" to "Bearer $view")) to
                "This grant is for a different action.",
            Triple("another blob", "/blobs/$OTHER_BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer $view")) to
                "This grant is for a different file.",
            Triple("another upload", "/blobs/$OTHER_UPLOAD_ID/grant-check-upload", arrayOf("Authorization" to "Bearer ${token(GrantAction.UPLOAD)}")) to
                "This grant is for a different upload.",
            Triple("an old fixed-date grant", "/blobs/$BLOB_ID/grant-check-info", arrayOf("Authorization" to "Bearer ${token(GrantAction.VIEW, NOW_SECONDS - 86_400 * 365)}")) to
                "This grant has expired. Ask the app for a new one.",
        )
        for ((request, message) in cases) {
            val (what, path, headers) = request
            assertRefused(get(path, *headers), message, what)
        }
    }

    @Test
    fun `a query Tomcat can't decode is a 401 too, with no stack trace in the log`(output: CapturedOutput) {
        val view = token(GrantAction.VIEW)
        for (query in listOf("grant=%zz", "grant=$view&x=%zz", "x=%zz", "grant=%")) {
            assertRefused(sent("/blobs/$BLOB_ID/grant-check-rendition?$query"), "This grant is not valid.", query)
        }
        assertRefused(sent("/blobs/$BLOB_ID/grant-check-info?grant=%zz"), "This request needs a grant.", "a query on a header-only route")
        assertRefused(sent("/blobs/$BLOB_ID/grant-check-rendition?x=%zz", "Bearer $view"), "This grant is not valid.", "a header grant")
        assertEquals(200, sent("/blobs/$BLOB_ID/grant-check-rendition?grant=$view").status)
        assertFalse("Unhandled store error" in output.all, output.all.takeLast(2000))
        assertFalse("InvalidParameterException" in output.all, output.all.takeLast(2000))
    }

    @Test
    fun `the store's own rendition route reads its query only after the grant has read all of it`(output: CapturedOutput) {
        val view = token(GrantAction.VIEW)
        for (query in listOf("download=%zz", "download=1&x=%zz", "x=%C3%28")) {
            assertRefused(sent("/blobs/$BLOB_ID/original?$query", "Bearer $view"), "This grant is not valid.", query)
        }
        val missing = sent("/blobs/$BLOB_ID/original?download=1", "Bearer $view")
        assertEquals(404, missing.status, "a good grant for a blob that isn't there: $missing")
        assertRefused(sent("/blobs/$BLOB_ID?x=%zz"), "This request needs a grant.", "blob info")
        assertFalse("Unhandled store error" in output.all, output.all.takeLast(2000))
        assertFalse("InvalidParameterException" in output.all, output.all.takeLast(2000))
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun grantKey(registry: DynamicPropertyRegistry) {
            registry.add(Grants.PUBLIC_KEY_ENV) { GrantFixtures.publicPem }
            registry.add(Grants.PRIVATE_KEY_ENV) { "" }
        }
    }
}
