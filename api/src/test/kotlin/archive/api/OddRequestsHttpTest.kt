package archive.api

import archive.api.auth.SignInRoutes
import archive.api.status.FakeStoreServer
import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.openapi.OddRequests
import archive.openapi.OddRequests.Route
import archive.openapi.OpenApiSpec
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.security.SecureRandom
import java.util.HexFormat
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The odd-request corpus (archive.openapi.OddRequests) on every route and on paths nothing serves, at the shipping
 * log levels and with org.apache and org.springframework at DEBUG: every refusal is a documented status with every
 * header, never a 5xx, and nothing the caller sent (nor an id) reaches the log.
 */
@ExtendWith(OutputCaptureExtension::class)
class OddRequestsHttpTest : ApiHttpTest() {
    private val marker = "oddmark" + HexFormat.of().formatHex(ByteArray(6).also(SecureRandom()::nextBytes))
    private val odd = OddRequests(marker)

    @Test
    fun `at the shipping log levels`(output: CapturedOutput) = corpus(output)

    @Test
    fun `with org apache and org springframework at DEBUG`(output: CapturedOutput) =
        atDebug("org.apache", "org.springframework") { corpus(output) }

    private fun corpus(output: CapturedOutput) {
        val start = output.all.length
        val parent = createFolder(ROOT, "odd $marker")
        val child = createFolder(parent, "odd child $marker")
        val nothing = UUID.randomUUID().toString()
        val owner = listOf(OddRequests.HOST, TestAccounts.HEADER to TestAccounts.OWNER.sub)
        val writes = owner + ("Origin" to TestAccounts.WEB_ORIGIN)
        val json = writes + ("Content-Type" to "application/json")
        val refusals = mapOf(TestAccounts.HEADER to setOf(401), "Origin" to setOf(403), "body" to setOf(413))
        fun route(method: String, path: String, ok: Set<Int>, body: String? = null, served: Set<String> = setOf(method)) = Route(
            method,
            path,
            if (body != null) json else if (method in setOf("GET", "HEAD")) owner else writes,
            body ?: if (method in setOf("POST", "PUT", "PATCH")) "" else null,
            ok,
            refusals,
            json = body != null,
            served = served + if ("GET" in served) setOf("HEAD") else emptySet(),
        )
        // The sign-in routes answer anyone; a path below them is an account route (401).
        val signIn = mapOf("path" to setOf(401), "body" to setOf(413))
        val folders = setOf("GET", "POST")
        val folder = setOf("PATCH", "DELETE")
        val asset = setOf("GET", "PATCH", "DELETE")
        val routes = listOf(
            Route("GET", "/api/health", ok = setOf(200), refusals = mapOf("method" to setOf(401, 403), "path" to setOf(401), "body" to setOf(413))),
            route("GET", "/api/status", setOf(200)),
            route("GET", "/api/me", setOf(200)),
            route("GET", "/api/folders", setOf(200), served = folders),
            route("POST", "/api/folders", setOf(201, 409), """{"parentId":"$parent","name":"$marker"}""", folders),
            route("PATCH", "/api/folders/$child", setOf(200, 409), """{"name":"odd child $marker"}""", folder),
            route("DELETE", "/api/folders/$nothing?recursive=false", setOf(404), served = folder),
            route("GET", "/api/folders/$parent/assets?limit=5", setOf(200)),
            route("GET", "/api/assets/$nothing", setOf(404), served = asset),
            route("PATCH", "/api/assets/$nothing", setOf(404), """{"name":"$marker.jpg"}""", asset),
            route("DELETE", "/api/assets/$nothing", setOf(404), served = asset),
            route("POST", "/api/assets/$nothing/view", setOf(404)),
            route("PUT", "/api/assets/$nothing/tags", setOf(404), """{"capturedOn":{"year":2020,"month":5,"day":1},"people":["$marker"]}"""),
            route("GET", "/api/people?q=$marker&limit=5", setOf(200)),
            route("POST", "/api/uploads", setOf(404), """{"folderId":"$nothing","name":"$marker.jpg","size":10,"mime":"image/jpeg"}"""),
            route("POST", "/api/uploads/$nothing/grant", setOf(404)),
            route("POST", "/api/uploads/$nothing/complete", setOf(404)),
            route("DELETE", "/api/uploads/$nothing", setOf(404)),
            route("GET", "/api/me/$marker", setOf(404)),
            Route("GET", SignInRoutes.START, ok = setOf(303), refusals = signIn, served = setOf("GET", "HEAD")),
            Route("GET", "${SignInRoutes.CALLBACK}?code=$marker&state=$marker&iss=$marker", ok = setOf(303), refusals = signIn, served = setOf("GET", "HEAD")),
            Route("POST", SignInRoutes.SIGN_OUT, listOf(OddRequests.HOST, "Origin" to TestAccounts.WEB_ORIGIN), "", setOf(204), signIn + ("Origin" to setOf(403))),
            Route("GET", "/$marker/", ok = setOf(404), refusals = mapOf("body" to setOf(413))),
            Route(
                "OPTIONS", "/api/folders", owner + ("Origin" to TestAccounts.WEB_ORIGIN) + ("Access-Control-Request-Method" to "POST"),
                ok = setOf(200, 403), refusals = refusals + ("method" to setOf(401, 403)) + ("path" to setOf(200)), served = folders,
            ),
        )
        val unknown = listOf("/$marker", "/api/$marker", "/api/folders/$parent/$marker", "/api/assets/$marker/tags", "/", "/api", "/error/$marker", "/$marker;x=%zz$marker")
        val asked = listOf("content-type", TestAccounts.HEADER.lowercase())
        val preflights = routes.flatMap { route ->
            odd.preflightCases(route, TestAccounts.WEB_ORIGIN, asked, setOf(200, 401, 403, 404)).map { it.copy(name = "${route.name}: ${it.name}") }
        }
        val cases = routes.flatMap { route -> odd.forRoute(route).map { it.copy(name = "${route.name}: ${it.name}") } } + preflights +
            odd.asteriskCases() +
            odd.unknownPaths(unknown, writes, setOf(400, 401, 403, 404)) +
            odd.unknownPaths(unknown, listOf(OddRequests.HOST), setOf(400, 401, 403, 404))
        // Status sets its own Cache-Control (private, max-age=...).
        val (status, rest) = cases.partition { it.name.startsWith("GET /api/status: ") }
        // The info text gives every route 413 for a body over 64 KiB, and 414.
        val problems = odd.undocumented(OpenApiSpec.api, routes, setOf(OddRequests.TOO_LONG, 413)) + odd.check(port, rest, EVERY_ANSWER) +
            odd.check(port, status, EVERY_ANSWER - "cache-control")
        val leaked = OddRequests.leaks(output.all.substring(start), listOf(marker, parent, child, TestAccounts.OWNER.sub, TestAccounts.OWNER.email))
        val warnings = OddRequests.warnings(output.all.substring(start))
        assertTrue(
            problems.isEmpty() && leaked.isEmpty() && warnings.isEmpty(),
            "${problems.size} of ${cases.size} answers are wrong:\n" + problems.take(60).joinToString("\n") +
                "\nthe log holds what the caller sent or an id:\n" + leaked.joinToString("\n") +
                "\nthe caller's errors are logged:\n" + warnings.joinToString("\n"),
        )
    }

    private fun createFolder(parentId: String, name: String): String {
        val response = http.post(
            "/api/folders",
            JSON.writeValueAsString(mapOf("parentId" to parentId, "name" to name)),
            TestAccounts.headers(TestAccounts.OWNER, origin = true),
        )
        assertEquals(201, response.status, response.toString())
        return JSON.readTree(response.text)["id"].asString()
    }

    companion object {
        private const val ROOT = "00000000-0000-4000-8000-000000000001"
        private val JSON: JsonMapper = JsonMapper.builder().build()

        /** A store that is on, so GET /api/status answers without the warning an unreachable one logs. */
        private val store = FakeStoreServer()

        @JvmStatic
        @DynamicPropertySource
        fun storeAddress(registry: DynamicPropertyRegistry) {
            registry.add("ARCHIVE_STORE_URL") { store.url }
            registry.add("ARCHIVE_STORE_INTERNAL_URL") { store.url }
        }

        @JvmStatic
        @AfterAll
        fun stopStore() = store.close()
    }
}
