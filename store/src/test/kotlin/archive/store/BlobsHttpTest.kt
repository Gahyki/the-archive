package archive.store

import archive.openapi.RawRequests
import archive.openapi.RequestCheck
import archive.store.contract.AcceptedMime
import archive.store.contract.BlobInfo
import archive.store.testing.Media
import archive.store.testing.StoreHttpTest
import archive.store.testing.TestGrants
import archive.store.testing.TestStore
import archive.store.testing.TestStore.Companion.newId
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading a blob's info and bytes, ranges, names, CORS, and deleting it. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class BlobsHttpTest {
    private val store = TestStore.start()
    private val bytes = Media.pdf("Range test")
    private val info: BlobInfo = store.put(bytes, AcceptedMime.PDF)

    @AfterAll
    fun stop() = store.close()

    @Test
    fun `GET blobs id answers BlobInfo with a view grant in the header, and only there`() {
        val token = TestGrants.view(info.blobId, "Report.pdf")
        val response = store.http.get("/blobs/${info.blobId}", store.bearer(token))
        assertEquals(200, response.status)
        assertEquals(info, TestStore.blobInfo(response))
        assertEquals("no-store", response.header("Cache-Control"))
        val inQuery = store.http.send("GET", "/blobs/${info.blobId}?grant=$token", check = RequestCheck.INVALID)
        assertEquals(401, inQuery.status)
    }

    @Test
    fun `a header or query value the firewall refuses once the route reads it is a 400 with every header, and isn't logged`(output: CapturedOutput) {
        val view = TestGrants.view(info.blobId, "Report.pdf")
        // NEL, a C1 control character: Tomcat takes it in a header, Spring Security's firewall refuses it when read.
        val nel = "\u0085"
        val original = "/blobs/${info.blobId}/original"
        val cases = mapOf(
            "Authorization, with no grant needed" to RawRequests.get("/blobs/${info.blobId}", "Host: x\r\nAuthorization: Bearer refusedmark.abc$nel\r\n"),
            "Range" to RawRequests.get(original, "Host: x\r\nAuthorization: Bearer $view\r\nRange: bytes=0-$nel\r\n"),
            "If-Range" to RawRequests.get(original, "Host: x\r\nAuthorization: Bearer $view\r\nRange: bytes=0-\r\nIf-Range: $nel\r\n"),
            "a query parameter's name" to RawRequests.get("$original?gr%01ant=1"),
        )
        for ((what, request) in cases) {
            val answer = RawRequests.send(store.port, request)
            assertEquals(400, answer.status, "$what: $answer")
            assertEquals("""{"error":{"code":"invalid_request","message":"Check what you sent."}}""", answer.body, what)
            assertEquals(StoreHttpTest.EVERY_ANSWER, answer.headers.filterKeys { it in StoreHttpTest.EVERY_ANSWER }, what)
        }
        for (logged in listOf("refusedmark", "RequestRejectedException", "Unhandled store error")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `what Tomcat refuses for a control character is a 400 with every header, and neither it nor a cookie Tomcat can't read is logged, at INFO or DEBUG`(output: CapturedOutput) {
        val original = "/blobs/${info.blobId}/original"
        val refused = mapOf(
            "Authorization" to RawRequests.get(original, "Host: x\r\nAuthorization: Bearer tokenmark.abc.def\u0001\r\n"),
            "Authorization, the control character inside" to RawRequests.get(original, "Host: x\r\nAuthorization: Bearer tokenmark\u001f.abc.def\r\n"),
            "Range" to RawRequests.get(original, "Host: x\r\nRange: bytes=0-\u0002rangemark\r\n"),
            "Cookie" to RawRequests.get(original, "Host: x\r\nCookie: session=cookiemark\u0007\r\n"),
            "a grant in the query" to "GET $original?grant=querymark.abc.def\u0001 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        )
        StoreHttpTest.atInfoThenDebug("org.apache") {
            for ((what, request) in refused) {
                val answer = RawRequests.send(store.port, request)
                assertEquals(400, answer.status, "$what: $answer")
                assertEquals("""{"error":{"code":"invalid_request","message":"Check what you sent."}}""", answer.body, what)
                assertEquals(StoreHttpTest.EVERY_ANSWER, answer.headers.filterKeys { it in StoreHttpTest.EVERY_ANSWER }, what)
            }
            val unreadable = RawRequests.get("/health", "Host: x\r\nCookie: session=sessionmark\"x\"\r\n")
            assertEquals(200, RawRequests.send(store.port, unreadable).status)
            // Tomcat's Parameters logs a query part with no '=' whole at DEBUG: a rendition URL that lost "grant=".
            val noEquals = RawRequests.get("$original?partmark", "Host: x\r\nAuthorization: Bearer ${TestGrants.view(info.blobId)}\r\n")
            assertEquals(200, RawRequests.send(store.port, noEquals).status)
        }
        val marks = listOf("tokenmark", "rangemark", "cookiemark", "querymark", "sessionmark", "partmark")
        for (logged in marks + listOf("HTTP request header", "cookie header")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `the original is served inline with its type, nosniff, a sandbox CSP and no caching`() {
        val response = store.rendition(info.blobId, "original", TestGrants.view(info.blobId, "Report.pdf"))
        assertEquals(200, response.status)
        assertContentEquals(bytes, response.body)
        assertEquals("application/pdf", response.header("Content-Type"))
        assertEquals(bytes.size.toString(), response.header("Content-Length"))
        assertEquals("bytes", response.header("Accept-Ranges"))
        assertEquals("nosniff", response.header("X-Content-Type-Options"))
        assertEquals("no-store", response.header("Cache-Control"))
        assertEquals("no-referrer", response.header("Referrer-Policy"))
        assertEquals("cross-origin", response.header("Cross-Origin-Resource-Policy"))
        assertEquals("default-src 'none'; frame-ancestors 'none'; sandbox", response.header("Content-Security-Policy"))
        assertEquals("inline; filename=\"Report.pdf\"; filename*=UTF-8''Report.pdf", response.header("Content-Disposition"))
    }

    @Test
    fun `a name whose extension doesn't fit the real type gets the real one added`() {
        val response = store.rendition(info.blobId, "original", TestGrants.view(info.blobId, "invoice.exe"), "&download=1")
        assertEquals(200, response.status)
        assertTrue(response.header("Content-Disposition")!!.startsWith("attachment; filename=\"invoice.exe.pdf\""))
    }

    @Test
    fun `download=1 asks for an attachment, and odd names are encoded, never used as paths`() {
        val name = "../../etc/\"passwd\" 東京.pdf"
        val response = store.rendition(info.blobId, "original", TestGrants.view(info.blobId, name), "&download=1")
        assertEquals(200, response.status)
        val disposition = response.header("Content-Disposition")!!
        assertTrue(disposition.startsWith("attachment; "), disposition)
        assertFalse("/" in disposition, disposition)
        assertTrue("filename=\".._.._etc__passwd_ __.pdf\"" in disposition, disposition)
        assertTrue("filename*=UTF-8''.._.._etc__passwd_%20%E6%9D%B1%E4%BA%AC.pdf" in disposition, disposition)
    }

    @Test
    fun `ranges - a middle one, an open-ended one, a suffix, one past the end, several, and If-Range`() {
        val token = TestGrants.view(info.blobId, "Report.pdf")
        fun get(range: String, extra: Map<String, String> = emptyMap()) = store.rendition(info.blobId, "original", token, headers = mapOf("Range" to range) + extra)

        val middle = get("bytes=10-19")
        assertEquals(206, middle.status)
        assertEquals("bytes 10-19/${bytes.size}", middle.header("Content-Range"))
        assertEquals("10", middle.header("Content-Length"))
        assertContentEquals(bytes.copyOfRange(10, 20), middle.body)

        val open = get("bytes=${bytes.size - 5}-")
        assertEquals(206, open.status)
        assertContentEquals(bytes.copyOfRange(bytes.size - 5, bytes.size), open.body)

        val suffix = get("bytes=-7")
        assertEquals(206, suffix.status)
        assertContentEquals(bytes.copyOfRange(bytes.size - 7, bytes.size), suffix.body)

        val past = get("bytes=${bytes.size}-")
        assertEquals(416, past.status)
        assertEquals("bytes */${bytes.size}", past.header("Content-Range"))
        assertEquals("invalid_request", past.errorCode())

        assertEquals(200, get("bytes=0-1,5-6").status, "several ranges get the whole file")

        val etag = middle.header("ETag")!!
        assertEquals(206, get("bytes=0-3", mapOf("If-Range" to etag)).status)
        assertEquals(200, get("bytes=0-3", mapOf("If-Range" to "\"something-else\"")).status)
    }

    @Test
    fun `an original cut short answers a plain 500, never under the file's length, range or ETag`() {
        val long = store.put(Media.concat(Media.pdf("Cut short"), ByteArray(200_000)), AcceptedMime.PDF)
        val token = TestGrants.view(long.blobId, "Long.pdf")
        FileChannel.open(store.blobDir(long.blobId).resolve("original"), StandardOpenOption.WRITE).use { it.truncate(100_000) }
        for (headers in listOf(emptyMap(), mapOf("Range" to "bytes=150000-"), mapOf("Range" to "bytes=10-19"))) {
            val response = store.rendition(long.blobId, "original", token, headers = headers)
            assertEquals(500, response.status, "$headers")
            assertEquals("internal", response.errorCode())
            for (name in listOf("ETag", "Content-Range", "Accept-Ranges", "Content-Disposition")) {
                assertNull(response.header(name), "$headers: $name")
            }
            response.header("Content-Length")?.let { assertEquals(response.body.size.toString(), it, "$headers") }
        }
    }

    @Test
    fun `no bytes without a matching view grant`() {
        assertEquals(401, store.rendition(info.blobId, "original", TestGrants.view("b".repeat(32))).status)
        assertEquals(401, store.http.get("/blobs/${info.blobId}/original").status)
        assertEquals(401, store.rendition(info.blobId, "original", TestGrants.delete(info.blobId)).status)
        assertEquals(401, store.rendition(info.blobId, "original", TestGrants.view(info.blobId, "x.pdf", expiresIn = -1)).status)
    }

    @Test
    fun `a missing rendition, a bad rendition name and a malformed id are 404`() {
        val token = TestGrants.view(info.blobId)
        val display = store.rendition(info.blobId, "display", token)
        assertEquals(404, display.status)
        assertEquals("There is no playable copy yet.", display.json().path("error").path("message").asString())
        assertEquals(404, store.rendition(info.blobId, "poster", token).status)
        assertEquals(404, store.rendition(info.blobId, "info.json", token, check = RequestCheck.INVALID).status)
        assertEquals(404, store.rendition("A".repeat(32), "original", token, check = RequestCheck.INVALID).status)
        assertEquals(404, store.rendition("b".repeat(32), "original", TestGrants.view("b".repeat(32))).status, "no such blob")
    }

    @Test
    fun `CORS - the web origin is allowed without credentials and sees the upload headers, others get nothing`() {
        val preflight = store.http.raw(
            "OPTIONS",
            "/uploads/${newId()}",
            headers = mapOf(
                "Origin" to TestStore.WEB_ORIGIN,
                "Access-Control-Request-Method" to "PATCH",
                "Access-Control-Request-Headers" to "authorization, content-type, upload-offset",
            ),
        )
        assertEquals(200, preflight.status)
        assertEquals("no-store", preflight.header("Cache-Control"), "a preflight is an answer too")
        assertEquals(TestStore.WEB_ORIGIN, preflight.header("Access-Control-Allow-Origin"))
        assertTrue("PATCH" in preflight.header("Access-Control-Allow-Methods").orEmpty())
        assertTrue("upload-offset" in preflight.header("Access-Control-Allow-Headers").orEmpty().lowercase())
        assertNull(preflight.header("Access-Control-Allow-Credentials"))

        val stranger = store.http.get("/health", mapOf("Origin" to "https://elsewhere.example"))
        assertNull(stranger.header("Access-Control-Allow-Origin"))
        val strangerPreflight = store.http.raw(
            "OPTIONS",
            "/health",
            headers = mapOf("Origin" to "https://elsewhere.example", "Access-Control-Request-Method" to "GET"),
        )
        assertEquals(403, strangerPreflight.status)

        val exposed = store.rendition(info.blobId, "original", TestGrants.view(info.blobId), headers = mapOf("Origin" to TestStore.WEB_ORIGIN))
        assertTrue("Content-Range" in exposed.header("Access-Control-Expose-Headers").orEmpty())
        assertTrue("Origin" in exposed.headerValues("Vary").joinToString())
    }

    @Test
    fun `a preflight that names an allowed header over and over is answered with each allowed name once`(output: CapturedOutput) {
        // Repeated, these names fill most of Tomcat's 8 KiB for a request; repeated in the answer, they don't fit its 8 KiB.
        val asked = "range,".repeat(1_300) + "RANGE,upload-offset,x-asked"
        for (path in listOf("/health", "/uploads/${newId()}", "/blobs/${info.blobId}/original")) {
            val headers = "Host: x\r\nOrigin: ${TestStore.WEB_ORIGIN}\r\nAccess-Control-Request-Method: GET\r\nAccess-Control-Request-Headers: $asked\r\n"
            val answer = RawRequests.send(store.port, "OPTIONS $path HTTP/1.1\r\n${headers}Connection: close\r\n\r\n")
            assertEquals(200, answer.status, "$path: ${answer.headers}")
            assertEquals("Range, Upload-Offset", answer.headers["access-control-allow-headers"], path)
            assertEquals(StoreHttpTest.EVERY_ANSWER, answer.headers.filterKeys { it in StoreHttpTest.EVERY_ANSWER }, path)
        }
        assertFalse("Error processing request" in output.all, output.all.takeLast(2000))
    }

    @Test
    fun `delete needs a delete grant for that blob, gives back its bytes, and is 404 after`() {
        val uploadId = store.upload(Media.pdf("to delete"), AcceptedMime.PDF)
        val doomed = TestStore.blobInfo(store.complete(uploadId))
        val usedBefore = store.store.usedBytes()

        assertEquals(401, store.delete(doomed.blobId, TestGrants.view(doomed.blobId)).status)
        assertEquals(401, store.delete(doomed.blobId, TestGrants.delete(info.blobId)).status)

        assertEquals(204, store.delete(doomed.blobId).status)
        assertEquals(usedBefore - doomed.size, store.store.usedBytes())
        val again = store.delete(doomed.blobId)
        assertEquals(404, again.status)
        assertEquals("not_found", again.errorCode())
        assertFalse(doomed.blobId in store.names("blobs/${doomed.blobId.substring(0, 2)}"))
        assertEquals(emptyList(), store.names("trash"))
        assertEquals(404, store.rendition(doomed.blobId, "original", TestGrants.view(doomed.blobId)).status)
        assertEquals(404, store.complete(uploadId).status, "a complete retry after the delete finds no blob")
    }
}
