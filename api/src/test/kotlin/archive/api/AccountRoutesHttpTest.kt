package archive.api

import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.openapi.OpenApiSpec
import archive.openapi.RequestCheck
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** x-auth as the api keeps it, with the real AccessPolicy: who gets past the account check, route by route. */
class AccountRoutesHttpTest : ApiHttpTest() {
    @Test
    fun `every account operation refuses the signed-out with 401 and members with 403, and health and the sign-in routes need nobody`() {
        val operations = OpenApiSpec.api.operations
        assertTrue(operations.any { it.auth == "account" })
        assertTrue(operations.any { it.auth == "sign-in" })
        for (operation in operations) {
            val path = operation.pathTemplate.replace(Regex("\\{[A-Za-z]+}"), UUID.randomUUID().toString())
            val check = if (operation.needsBody) RequestCheck.INVALID else RequestCheck.VALID
            val origin = if (operation.method == "GET") emptyMap() else mapOf("Origin" to TestAccounts.WEB_ORIGIN)
            val signedOut = http.send(operation.method, path, headers = origin, check = check)
            if (operation.auth == "none") {
                assertEquals(200, signedOut.status, "$operation signed out")
                continue
            }
            if (operation.auth == "sign-in") {
                // Sign-in isn't set up here: start and callback point the browser at that, and sign-out clears the cookies.
                val expected = if (operation.method == "GET") 303 else 204
                assertEquals(expected, signedOut.status, "$operation signed out")
                assertEquals(expected, http.send(operation.method, path, headers = TestAccounts.headers(TestAccounts.MEMBER) + origin, check = check).status)
                continue
            }
            assertEquals("account", operation.auth, "$operation")
            assertEquals(401, signedOut.status, "$operation signed out")
            assertEquals("unauthenticated", signedOut.errorCode())
            val member = http.send(operation.method, path, headers = TestAccounts.headers(TestAccounts.MEMBER) + origin, check = check)
            assertEquals(403, member.status, "$operation as a member")
            assertEquals("forbidden", member.errorCode())
        }
    }

    @Test
    fun `an admitted account reaches account routes`() {
        val owner = http.get("/api/me", TestAccounts.headers(TestAccounts.OWNER))
        assertEquals(200, owner.status)
        val account = owner.json().path("account")
        assertEquals(listOf("test:owner", "owner@example.com", "owner"), listOf("sub", "email", "role").map { account.path(it).asString() })
        assertEquals(3, account.size())
        assertEquals(200, http.get("/api/me", TestAccounts.headers(TestAccounts.PREMIUM)).status)
    }

    @Test
    fun `JSON bodies over 64 KiB are refused with 413`() {
        val response = http.post(
            "/api/folders",
            """{"parentId":"00000000-0000-4000-8000-000000000001","name":"${"x".repeat(100_000)}"}""",
            TestAccounts.headers(TestAccounts.OWNER, origin = true),
            check = RequestCheck.INVALID,
        )
        assertEquals(413, response.status)
        assertEquals("payload_too_large", response.errorCode())
    }
}
