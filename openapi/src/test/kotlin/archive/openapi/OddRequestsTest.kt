package archive.openapi

import kotlin.test.Test
import kotlin.test.assertEquals

class OddRequestsTest {
    private val odd = OddRequests("oddmark")

    @Test
    fun `undocumented holds a route to every status its own cases allow, but not those of other paths and methods`() {
        val health = OddRequests.Route("GET", "/api/health", ok = setOf(200))
        assertEquals(emptyList(), odd.undocumented(OpenApiSpec.api, listOf(health)))
        assertEquals(
            listOf("health (GET /api/health) does not document 413"),
            odd.undocumented(OpenApiSpec.api, listOf(health.copy(json = true))),
            "its JSON cases may answer 413",
        )
    }

    @Test
    fun `a header an answer sends twice keeps both values`() {
        val headers = RawRequests.headersOf(listOf("Cache-Control: no-store", "cache-control: max-age=60", "Vary: Origin"))
        assertEquals(mapOf("cache-control" to "no-store, max-age=60", "vary" to "Origin"), headers)
    }
}
