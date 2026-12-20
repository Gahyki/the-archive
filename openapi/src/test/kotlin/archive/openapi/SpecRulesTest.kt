package archive.openapi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Rules both specs keep, so both apps and the web can rely on them. */
class SpecRulesTest {
    @Test
    fun `operation ids are unique`() {
        for (spec in listOf(OpenApiSpec.api, OpenApiSpec.store)) {
            val ids = spec.operations.map { it.id }
            assertEquals(ids.size, ids.toSet().size, "${spec.name} has duplicate operation ids")
        }
    }

    @Test
    fun `api paths are all under api and state-changing ones need an account, but sign-out`() {
        for (operation in OpenApiSpec.api.operations) {
            assertTrue(operation.pathTemplate.startsWith("/api/"), operation.toString())
            val auth = operation.node.path("x-auth").asString()
            assertTrue(auth in setOf("none", "account", "sign-in"), "$operation has x-auth $auth")
            if (operation.method != "GET" && operation.id != "signOut") {
                assertEquals("account", auth, operation.toString())
            }
        }
        val byAuth = OpenApiSpec.api.operations.groupBy({ it.node.path("x-auth").asString() }, { it.id })
        assertEquals(listOf("health"), byAuth["none"])
        assertEquals(listOf("signIn", "signInCallback", "signOut"), byAuth["sign-in"])
    }

    @Test
    fun `every store route but health needs a grant`() {
        for (operation in OpenApiSpec.store.operations) {
            val grant = operation.node.path("x-grant").asString()
            if (operation.id == "health") {
                assertEquals("none", grant)
            } else {
                assertTrue(grant in setOf("upload", "complete", "view", "delete"), "$operation has x-grant $grant")
                assertTrue(operation.node.path("security").size() > 0, "$operation declares no security")
            }
        }
    }

    @Test
    fun `every operation documents a 500, and every JSON error is an ApiError`() {
        for (spec in listOf(OpenApiSpec.api, OpenApiSpec.store)) {
            for (operation in spec.operations) {
                val responses = operation.node.path("responses")
                assertTrue(responses.has("500"), "$operation has no 500")
                for ((status, raw) in responses.properties()) {
                    if (status.toInt() < 400) {
                        continue
                    }
                    val content = spec.resolveNode(raw).path("content")
                    if (operation.method == "HEAD") {
                        assertTrue(content.isMissingNode, "$operation $status: HEAD answers have no body")
                        continue
                    }
                    val schema = content.path("application/json").path("schema").path("\$ref").asString("")
                    assertEquals("#/components/schemas/ApiError", schema, "$operation $status")
                }
            }
        }
    }

    @Test
    fun `the shapes both specs share are the same in each`() {
        for (name in listOf("AcceptedMime", "AssetKind", "DerivativeState", "PartialDate", "HealthResponse", "ErrorCode", "ApiError", "BlobId")) {
            assertEquals(OpenApiSpec.api.schemaNode(name), OpenApiSpec.store.schemaNode(name), name)
        }
    }
}
