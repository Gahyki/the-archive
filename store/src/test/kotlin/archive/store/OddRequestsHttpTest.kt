package archive.store

import archive.openapi.OddRequests
import archive.openapi.OddRequests.Route
import archive.openapi.OpenApiSpec
import archive.store.contract.AcceptedMime
import archive.store.contract.BlobInfo
import archive.store.contract.StoreHeaders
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
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.HexFormat
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The odd-request corpus (archive.openapi.OddRequests) on every route and on paths nothing serves, at the shipping
 * log levels and with org.apache and org.springframework at DEBUG: every refusal is a documented status with every
 * header, never a 5xx, and nothing the caller sent (nor a grant or an id) reaches the log.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(OutputCaptureExtension::class)
class OddRequestsHttpTest {
    private val store = TestStore.start()
    private val marker = "oddmark" + HexFormat.of().formatHex(ByteArray(6).also(SecureRandom()::nextBytes))
    private val odd = OddRequests(marker)
    private val pdf = Media.pdf("Odd requests")
    private val info: BlobInfo = store.put(pdf, AcceptedMime.PDF)

    @AfterAll
    fun stop() = store.close()

    @Test
    fun `at the shipping log levels`(output: CapturedOutput) = corpus(output)

    @Test
    fun `with org apache and org springframework at DEBUG`(output: CapturedOutput) =
        StoreHttpTest.atDebug("org.apache", "org.springframework") { corpus(output) }

    private fun corpus(output: CapturedOutput) {
        val start = output.all.length
        val blob = info.blobId
        val view = TestGrants.view(blob, "$marker.pdf")
        val uploadId = newId()
        val uploadGrant = TestGrants.upload(uploadId, newId(), pdf.size.toLong(), AcceptedMime.PDF.wire)
        val abort = newId()
        val abortGrant = TestGrants.upload(abort, newId(), 10, AcceptedMime.PDF.wire)
        val complete = newId()
        val completeGrant = TestGrants.complete(complete)
        val other = HexFormat.of().formatHex(ByteArray(16).also(SecureRandom()::nextBytes))
        val deleteGrant = TestGrants.delete(other)
        fun bearer(token: String) = listOf(OddRequests.HOST, "Authorization" to "Bearer $token")
        // Each cut chunk needs an upload of its own: the corpus finishes the one above long before its size cases.
        val cut = List(2) { newId() }
        val cutGrants = cut.map { TestGrants.upload(it, newId(), pdf.size.toLong(), AcceptedMime.PDF.wire) }
        // A malformed Origin is a refused one (Spring's CORS processor): 403 origin_refused.
        val origin = mapOf("Origin" to setOf(403))
        val granted = origin + mapOf("Authorization" to setOf(401), "path" to setOf(401), "query" to setOf(401), "method" to setOf(401))
        val upload = setOf("HEAD", "PATCH", "DELETE")
        val blobs = setOf("GET", "DELETE")
        fun chunk(grant: String) = bearer(grant) + ("Content-Type" to StoreHeaders.CHUNK_CONTENT_TYPE) + (StoreHeaders.UPLOAD_OFFSET to "0")
        val preflight = listOf(OddRequests.HOST, "Origin" to TestStore.WEB_ORIGIN, "Access-Control-Request-Method" to "GET")
        val refusedPreflight = setOf(403)
        val routes = listOf(
            Route("GET", "/health", ok = setOf(200), refusals = origin),
            Route("HEAD", "/uploads/$uploadId", bearer(uploadGrant), ok = setOf(200, 404), refusals = granted, served = upload),
            Route(
                "PATCH", "/uploads/$uploadId", chunk(uploadGrant), pdf.toString(Charsets.ISO_8859_1), setOf(204, 409),
                granted + (StoreHeaders.UPLOAD_OFFSET to setOf(409)) + ("Content-Type" to setOf(415)), served = upload,
            ),
            Route("DELETE", "/uploads/$abort", bearer(abortGrant), ok = setOf(204, 404), refusals = granted, served = upload),
            Route("POST", "/uploads/$complete/complete", bearer(completeGrant), "", setOf(404, 409), granted),
            Route("GET", "/blobs/$blob", bearer(view), ok = setOf(200), refusals = granted, served = blobs),
            Route(
                "GET", "/blobs/$blob/original?grant=${URLEncoder.encode(view, Charsets.UTF_8)}&download=1",
                ok = setOf(200), refusals = granted + ("Range" to setOf(206, 416)),
            ),
            Route(
                "GET", "/blobs/$blob/original", bearer(view) + ("Range" to "bytes=0-9"), ok = setOf(206),
                refusals = granted + ("Range" to setOf(200, 206, 416)) + ("If-Range" to setOf(200, 206)),
            ),
            Route("DELETE", "/blobs/$other", bearer(deleteGrant), ok = setOf(404), refusals = granted, served = blobs),
            Route(
                "OPTIONS", "/blobs/$blob", preflight, ok = setOf(200),
                refusals = mapOf(
                    "Origin" to refusedPreflight,
                    "Access-Control-Request-Method" to refusedPreflight,
                    "Access-Control-Request-Headers" to refusedPreflight,
                    "path" to setOf(200),
                    "method" to setOf(401),
                ),
                served = blobs,
            ),
            Route("GET", "/blobs/$marker/", ok = setOf(404), refusals = origin),
        )
        val unknown = listOf(
            "/$marker", "/blobs/$marker", "/blobs/$marker/$marker/x", "/uploads/$marker/complete/x", "/health/$marker",
            "/blobs/$blob/original/$marker", "/", "/error/$marker", "/$marker;x=%zz$marker",
        )
        val cutRoutes = cut.zip(cutGrants).map { (id, grant) ->
            Route("PATCH", "/uploads/$id", chunk(grant), pdf.toString(Charsets.ISO_8859_1), setOf(204))
        }
        val asked = listOf("range", "authorization", "content-type", StoreHeaders.UPLOAD_OFFSET.lowercase())
        val preflights = routes.flatMap { route ->
            odd.preflightCases(route, TestStore.WEB_ORIGIN, asked, setOf(200, 403)).map { it.copy(name = "${route.name}: ${it.name}") }
        }
        val cases = routes.flatMap { route -> odd.forRoute(route).map { it.copy(name = "${route.name}: ${it.name}") } } + preflights +
            odd.cutShort(cutRoutes[0]) + odd.cutAndReset(cutRoutes[1]) +
            odd.asteriskCases() +
            odd.unknownPaths(unknown, bearer(view), setOf(400, 401, 404)) +
            odd.unknownPaths(unknown, listOf(OddRequests.HOST), setOf(400, 401, 404))
        // Content-Disposition carries the view grant's file name, which holds the marker.
        val problems = odd.undocumented(OpenApiSpec.store, routes) +
            odd.check(store.port, cases, StoreHttpTest.EVERY_ANSWER, signed = setOf("content-disposition"))
        val secrets = listOf(marker, blob, view, uploadId, uploadGrant, abort, abortGrant, complete, completeGrant, other, deleteGrant) + cut + cutGrants
        val leaked = OddRequests.leaks(output.all.substring(start), secrets)
        // Refused grants are logged, at most once a minute each and without ids (RefusalLog).
        val warnings = OddRequests.warnings(output.all.substring(start), except = setOf("archive.store.grants.RefusalLog"))
        assertTrue(
            problems.isEmpty() && leaked.isEmpty() && warnings.isEmpty(),
            "${problems.size} of ${cases.size} answers are wrong:\n" + problems.take(60).joinToString("\n") +
                "\nthe log holds what the caller sent, a grant or an id:\n" + leaked.joinToString("\n") +
                "\nthe caller's errors are logged:\n" + warnings.joinToString("\n"),
        )
    }
}
