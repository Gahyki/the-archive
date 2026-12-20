package archive.store

import archive.grant.GrantAction
import archive.store.grants.GrantRefused
import archive.store.grants.GrantTokens
import archive.store.grants.RefuseEveryGrant
import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GrantTokensTest {
    private fun request(vararg authorization: String, grant: String? = null) = MockHttpServletRequest().apply {
        authorization.forEach { addHeader("Authorization", it) }
        grant?.let { addParameter("grant", it) }
    }

    @Test
    fun `the grant comes from a Bearer header, or the query where the route allows it`() {
        assertEquals("a.b.c", GrantTokens.fromRequest(request("Bearer a.b.c"), allowQuery = false))
        assertEquals("q.r.s", GrantTokens.fromRequest(request(grant = "q.r.s"), allowQuery = true))
        assertNull(GrantTokens.fromRequest(request(grant = "q.r.s"), allowQuery = false))
    }

    @Test
    fun `anything else is no grant`() {
        assertNull(GrantTokens.fromRequest(request("Basic dXNlcg=="), allowQuery = true))
        assertNull(GrantTokens.fromRequest(request("Bearer a b"), allowQuery = true))
        assertNull(GrantTokens.fromRequest(request("Bearer a", "Bearer b"), allowQuery = true))
        assertNull(GrantTokens.fromRequest(request("Bearer "), allowQuery = true))
        assertNull(GrantTokens.fromRequest(request(grant = ""), allowQuery = true))
    }

    @Test
    fun `without a public key every grant is refused`() {
        for (action in GrantAction.entries) {
            assertEquals(401, assertFailsWith<GrantRefused> { RefuseEveryGrant.verify("anything", action) }.status)
        }
    }
}
