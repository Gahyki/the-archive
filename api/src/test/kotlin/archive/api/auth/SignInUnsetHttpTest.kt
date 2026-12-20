package archive.api.auth

import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import kotlin.test.Test
import kotlin.test.assertEquals

/** With ARCHIVE_OIDC_ISSUER unset the sign-in routes are still there, and say sign-in isn't set up. */
class SignInUnsetHttpTest : ApiHttpTest() {
    @Test
    fun `start and callback send the browser to sign-in=unavailable, setting no cookie`() {
        for (path in listOf(SignInRoutes.START, "${SignInRoutes.CALLBACK}?code=x&state=y&iss=z", SignInRoutes.CALLBACK)) {
            val answer = http.get(path, TestAccounts.headers(TestAccounts.OWNER))
            assertEquals(303, answer.status, path)
            assertEquals("/#sign-in=unavailable", answer.header("Location"))
            assertEquals(emptyList(), answer.headerValues("Set-Cookie"))
            assertEquals("no-store", answer.header("Cache-Control"))
        }
    }

    @Test
    fun `sign-out clears both cookies under either name, and still needs the app's Origin`() {
        val answer = http.post(SignInRoutes.SIGN_OUT, headers = mapOf("Origin" to TestAccounts.WEB_ORIGIN))
        assertEquals(204, answer.status)
        assertEquals(
            listOf(
                "__Host-archive-signin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax; Secure",
                "__Host-archive-session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax; Secure",
                "archive-signin=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
                "archive-session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax",
            ),
            answer.headerValues("Set-Cookie"),
        )
        val refused = http.post(SignInRoutes.SIGN_OUT)
        assertEquals(403, refused.status)
        assertEquals("origin_refused", refused.errorCode())
    }
}
