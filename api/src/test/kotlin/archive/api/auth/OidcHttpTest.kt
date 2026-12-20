package archive.api.auth

import archive.api.testing.RequiresDatabase
import archive.api.testing.TestDatabase
import archive.grant.TestClock
import archive.openapi.OpenApiSpec
import archive.openapi.RequestCheck
import archive.openapi.SpecClient
import archive.openapi.SpecResponse
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Base64

/**
 * The real api with the real OIDC sign-in, not the tests' account header, on
 * a random 127.0.0.1 port against its own Postgres, with a fake provider on
 * loopback (each class registers its own) and a clock the tests move. Over
 * http on loopback, so the cookies are archive-signin and archive-session,
 * without Secure.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["HOST=127.0.0.1", "ARCHIVE_WEB_ORIGINS=${OidcHttpTest.WEB_ORIGIN}"],
)
@TestPropertySource(
    properties = [
        "ARCHIVE_DEV_ACCOUNT=",
        "ARCHIVE_OIDC_CLIENT_ID=${OidcFixtures.CLIENT_ID}",
        "ARCHIVE_OIDC_REDIRECT_URL=${OidcFixtures.REDIRECT_URL}",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
        "ARCHIVE_GRANT_PUBLIC_KEY=",
    ],
)
@ExtendWith(RequiresDatabase::class)
@Import(OidcHttpTest.Clocks::class)
abstract class OidcHttpTest {
    @TestConfiguration(proxyBeanMethods = false)
    class Clocks {
        @Bean
        @Primary
        fun testClock() = TestClock()
    }

    @LocalServerPort
    var port: Int = 0

    @Autowired
    lateinit var clock: TestClock

    val http: SpecClient by lazy { SpecClient(OpenApiSpec.api, URI("http://127.0.0.1:$port")) }

    /** Where start sent the browser, and the state cookie's value. */
    class Started(val query: Map<String, String>, val cookie: String) {
        val state get() = query.getValue("state")
        val nonce get() = query.getValue("nonce")
    }

    fun start(): Started {
        val answer = http.get(SignInRoutes.START)
        check(answer.status == 302) { answer.toString() }
        val location = URI(answer.header("Location")!!)
        val query = location.rawQuery.split('&').associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
        return Started(query, value(answer, STATE_COOKIE)!!)
    }

    fun callback(query: String, cookie: String? = null, check: RequestCheck = RequestCheck.VALID): SpecResponse =
        http.get("${SignInRoutes.CALLBACK}?$query", cookie?.let { mapOf("Cookie" to "$STATE_COOKIE=$it") }.orEmpty(), check)

    /** The query TheWeb sends back after a sign-in, iss and state included. */
    fun answered(started: Started, code: String = "fake-code-1", issuer: String) =
        "code=$code&state=${encode(started.state)}&iss=${encode(issuer)}"

    fun session(cookie: String): Map<String, String> = mapOf("Cookie" to "$SESSION_COOKIE=$cookie")

    /** What a session cookie holds, opened with the test's own session secret. */
    fun opened(cookie: String): Session? = Session.from(SealedCookie(Base64.getUrlDecoder().decode(SESSION_SECRET), "session", SESSION_COOKIE).open(cookie))

    companion object {
        const val WEB_ORIGIN = "http://127.0.0.1:4720"
        const val STATE_COOKIE = "archive-signin"
        const val SESSION_COOKIE = "archive-session"

        /** Made at run time, like every key the tests use. */
        val SESSION_SECRET: String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

        fun register(registry: DynamicPropertyRegistry, provider: FakeProvider) {
            registry.add("DATABASE_URL") { TestDatabase.fresh() }
            registry.add("ARCHIVE_OIDC_ISSUER") { provider.issuer }
            registry.add("ARCHIVE_OIDC_CLIENT_SECRET") { OidcFixtures.CLIENT_SECRET }
            registry.add("ARCHIVE_SESSION_SECRET") { SESSION_SECRET }
        }

        fun encode(value: String): String = java.net.URLEncoder.encode(value, Charsets.UTF_8)

        /** The value an answer sets for a cookie: null when it doesn't set it, "" when it clears it. */
        fun value(answer: SpecResponse, name: String): String? =
            answer.headerValues("Set-Cookie").lastOrNull { it.startsWith("$name=") }?.substringAfter('=')?.substringBefore(';')
    }
}
