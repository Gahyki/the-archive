package archive.store.grants

import archive.grant.GrantAction
import archive.grant.GrantChecker
import archive.grant.GrantFixtures
import archive.grant.GrantFixtures.BLOB_ID
import archive.grant.GrantFixtures.OTHER_BLOB_ID
import archive.grant.GrantFixtures.OTHER_UPLOAD_ID
import archive.grant.GrantFixtures.UPLOAD_ID
import archive.grant.GrantFixtures.token
import archive.grant.TestClock
import jakarta.servlet.http.HttpServletRequest
import org.apache.tomcat.util.http.InvalidParameterException
import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull

class RouteGrantsTest {
    private val clock = TestClock()
    private val logs = mutableListOf<String>()
    private val refusals = RefusalLog(clock) { logs += it }
    private val grants = RouteGrants(Ed25519GrantVerifier(GrantChecker(GrantFixtures.pair.public), clock, refusals), refusals)

    private fun request(authorization: String? = null, grant: String? = null) = MockHttpServletRequest().apply {
        authorization?.let { addHeader("Authorization", it) }
        grant?.let { addParameter("grant", it) }
    }

    /**
     * What Tomcat does with a query it can't decode: the first parameter read
     * throws, and later reads quietly see the parameters before the bad one.
     */
    private fun undecodable(authorization: String? = null, before: String? = null) = object : MockHttpServletRequest() {
        private var read = false

        private fun once() {
            if (!read) {
                read = true
                throw InvalidParameterException("Character decoding failed.")
            }
        }

        override fun getParameterValues(name: String): Array<String>? = once().let { super.getParameterValues(name) }

        override fun getParameter(name: String): String? = once().let { super.getParameter(name) }

        override fun getParameterMap(): Map<String, Array<String>> = once().let { super.getParameterMap() }
    }.apply {
        authorization?.let { addHeader("Authorization", it) }
        before?.let { addParameter("grant", it) }
    }

    private fun bearer(action: GrantAction) = request("Bearer ${token(action)}")

    private fun refused(message: String? = null, call: () -> Any): GrantRefused {
        val refusal = assertFailsWith<GrantRefused> { call() }
        message?.let { assertEquals(it, refusal.publicMessage) }
        return refusal
    }

    private val routes: Map<String, (HttpServletRequest, String) -> Any> = mapOf(
        "uploadStatus, uploadChunk, uploadAbort" to grants::upload,
        "uploadComplete" to grants::complete,
        "blobInfo" to grants::blobInfo,
        "blobRendition" to grants::rendition,
        "blobDelete" to grants::blobDelete,
    )

    @Test
    fun `reads the Bearer header, and the grant query only on renditions`() {
        val view = token(GrantAction.VIEW)
        assertEquals(BLOB_ID, grants.blobInfo(request("Bearer $view"), BLOB_ID).blobId)
        assertEquals(BLOB_ID, grants.rendition(request(grant = view), BLOB_ID).blobId)
        refused("This request needs a grant.") { grants.blobInfo(request(grant = view), BLOB_ID) }
        refused("This request needs a grant.") { grants.upload(request(grant = token(GrantAction.UPLOAD)), UPLOAD_ID) }
        refused("This request needs a grant.") { grants.blobDelete(request(grant = token(GrantAction.DELETE)), BLOB_ID) }
    }

    @Test
    fun `a malformed Authorization header never falls back to the query`() {
        val view = token(GrantAction.VIEW)
        for (authorization in listOf("bearer $view", "Basic $view", "Bearer  $view", "Bearer $view x", "Bearer", "Bearer ")) {
            val request = request(authorization, grant = view)
            assertNull(GrantTokens.fromRequest(request, allowQuery = true), authorization)
            refused("This request needs a grant.") { grants.rendition(request, BLOB_ID) }
        }
        val twice = request("Bearer $view").apply { addHeader("Authorization", "Bearer $view") }
        refused("This request needs a grant.") { grants.blobInfo(twice, BLOB_ID) }
        val twoQueries = request().apply { addParameter("grant", view, view) }
        refused("This request needs a grant.") { grants.rendition(twoQueries, BLOB_ID) }
    }

    @Test
    fun `a query Tomcat can't decode is a refused grant where the grant may come from the query`() {
        val view = token(GrantAction.VIEW)
        refused("This grant is not valid.") { grants.rendition(undecodable(), BLOB_ID) }
        refused("This grant is not valid.") { grants.rendition(undecodable(before = view), BLOB_ID) }
        refused("This grant is not valid.") { grants.rendition(undecodable("Bearer $view"), BLOB_ID) }
        refused("This request needs a grant.") { grants.blobInfo(undecodable(), BLOB_ID) }
        assertEquals(BLOB_ID, grants.blobInfo(undecodable("Bearer $view"), BLOB_ID).blobId)
    }

    @Test
    fun `each route needs its own action's grant`() {
        val wrong = mapOf(
            "uploadStatus, uploadChunk, uploadAbort" to GrantAction.COMPLETE,
            "uploadComplete" to GrantAction.UPLOAD,
            "blobInfo" to GrantAction.DELETE,
            "blobRendition" to GrantAction.UPLOAD,
            "blobDelete" to GrantAction.VIEW,
        )
        for ((route, call) in routes) {
            val id = if (route.startsWith("upload")) UPLOAD_ID else BLOB_ID
            refused("This grant is for a different action.") { call(bearer(wrong.getValue(route)), id) }
        }
    }

    @Test
    fun `a grant opens only the upload or blob it names`() {
        val cases = listOf(
            Triple("upload", GrantAction.UPLOAD, OTHER_UPLOAD_ID),
            Triple("upload", GrantAction.UPLOAD, "40000000-0000-4000-8000-00000000000A"),
            Triple("upload", GrantAction.UPLOAD, ""),
            Triple("complete", GrantAction.COMPLETE, OTHER_UPLOAD_ID),
            Triple("blob", GrantAction.VIEW, OTHER_BLOB_ID),
            Triple("blob", GrantAction.VIEW, "$BLOB_ID/../x"),
            Triple("blob", GrantAction.DELETE, OTHER_BLOB_ID),
        )
        for ((what, action, id) in cases) {
            val message = if (what == "blob") "This grant is for a different file." else "This grant is for a different upload."
            when (action) {
                GrantAction.UPLOAD -> refused(message) { grants.upload(bearer(action), id) }
                GrantAction.COMPLETE -> refused(message) { grants.complete(bearer(action), id) }
                GrantAction.VIEW -> {
                    refused(message) { grants.blobInfo(bearer(action), id) }
                    refused(message) { grants.rendition(bearer(action), id) }
                }
                GrantAction.DELETE -> refused(message) { grants.blobDelete(bearer(action), id) }
            }
        }
        assertEquals(BLOB_ID, grants.blobDelete(bearer(GrantAction.DELETE), BLOB_ID).blobId)
        assertEquals(UPLOAD_ID, grants.upload(bearer(GrantAction.UPLOAD), UPLOAD_ID).uploadId)
        assertEquals(UPLOAD_ID, grants.complete(bearer(GrantAction.COMPLETE), UPLOAD_ID).uploadId)
    }

    @Test
    fun `a grant for another id is logged with its action, never the ids, at most once a minute`() {
        refused { grants.blobInfo(bearer(GrantAction.VIEW), OTHER_BLOB_ID) }
        assertEquals(listOf("Archive store: refused a view grant for another file than the path names."), logs)
        refused { grants.upload(bearer(GrantAction.UPLOAD), OTHER_UPLOAD_ID) }
        assertEquals(1, logs.size, "the same kind within a minute")
        clock.now = clock.now.plusSeconds(RefusalLog.INTERVAL_SECONDS)
        refused { grants.upload(bearer(GrantAction.UPLOAD), OTHER_UPLOAD_ID) }
        assertEquals("Archive store: refused an upload grant for another upload than the path names.", logs.last())
        assertEquals(BLOB_ID, grants.blobInfo(bearer(GrantAction.VIEW), BLOB_ID).blobId)
        assertEquals(2, logs.size)
        for (id in listOf(BLOB_ID, OTHER_BLOB_ID, UPLOAD_ID, OTHER_UPLOAD_ID)) {
            assertFalse(logs.any { id in it }, "a log line holds an id")
        }
    }

    @Test
    fun `every refusal is 401 grant_refused`() {
        val refusal = refused { grants.blobInfo(request("Bearer x.y.z"), BLOB_ID) }
        assertEquals(401, refusal.status)
        assertEquals("grant_refused", refusal.code.wire)
    }
}
