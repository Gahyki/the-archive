package archive.api.auth

import archive.api.auth.FakeProvider.Companion.DISCOVERY
import archive.api.auth.FakeProvider.Companion.TOKEN
import archive.openapi.OddRequests
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import kotlin.test.Test
import kotlin.test.assertEquals

/** A discovery document with an endpoint off the issuer's origin is refused: sign-in can't start, and the client secret goes nowhere. */
@ExtendWith(OutputCaptureExtension::class)
class SignInDiscoveryHttpTest : OidcHttpTest() {
    companion object {
        private val provider = FakeProvider().apply {
            discovery += ("token_endpoint" to "https://elsewhere.example/api/oauth2/token")
        }

        @JvmStatic
        @DynamicPropertySource
        fun oidc(registry: DynamicPropertyRegistry) = register(registry, provider)

        @JvmStatic
        @AfterAll
        fun stopProvider() = provider.close()
    }

    @Test
    fun `start answers 503 sign_in_unavailable, and asks again next time`(output: CapturedOutput) {
        for (time in 1..2) {
            val answer = http.get(SignInRoutes.START)
            assertEquals(503, answer.status)
            assertEquals("sign_in_unavailable", answer.errorCode())
            assertEquals(emptyList(), answer.headerValues("Set-Cookie"))
            assertEquals(time, provider.count(DISCOVERY))
        }
        assertEquals(0, provider.count(TOKEN))
        val warnings = OddRequests.warnings(output.all)
        assertEquals(2, warnings.count { "Sign-in couldn't start: The provider's discovery document has no token_endpoint on the issuer's origin." in it }, warnings.toString())
        assertEquals(emptyList(), OddRequests.leaks(output.all, listOf("elsewhere.example", OidcFixtures.CLIENT_SECRET)))
    }
}
