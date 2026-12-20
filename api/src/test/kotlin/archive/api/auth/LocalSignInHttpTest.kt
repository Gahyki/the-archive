package archive.api.auth

import archive.api.testing.RequiresDatabase
import archive.api.testing.TestAccounts
import archive.api.testing.TestDatabase
import archive.openapi.OpenApiSpec
import archive.openapi.SpecClient
import archive.openapi.SpecRequest
import archive.openapi.SpecResponse
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestPropertySource
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The real api with the real local sign-in (ARCHIVE_DEV_ACCOUNT), not the
 * tests' account header, on a random 127.0.0.1 port against its own Postgres.
 * Sign-in and key settings are blank unless a class sets them, whatever the shell has.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["HOST=127.0.0.1", "ARCHIVE_WEB_ORIGINS=${TestAccounts.WEB_ORIGIN}"],
)
@TestPropertySource(
    properties = [
        "ARCHIVE_DEV_ACCOUNT=",
        "ARCHIVE_OIDC_ISSUER=",
        "ARCHIVE_OIDC_CLIENT_ID=",
        "ARCHIVE_OIDC_CLIENT_SECRET=",
        "ARCHIVE_OIDC_REDIRECT_URL=",
        "ARCHIVE_SESSION_SECRET=",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
    ],
)
@ExtendWith(RequiresDatabase::class)
abstract class LocalSignInHttpTest {
    @LocalServerPort
    var port: Int = 0

    val http: SpecClient by lazy { SpecClient(OpenApiSpec.api, URI("http://127.0.0.1:$port")) }

    /**
     * Exactly these headers, Host included (java.net.http won't send a Host of
     * our choosing), over HTTP/1.0 so the answer ends with the connection.
     * Answers to requests in the spec are held to it.
     */
    fun raw(method: String, path: String, vararg headers: Pair<String, String>): SpecResponse {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 10_000
            val head = buildString {
                append("$method $path HTTP/1.0\r\n")
                headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("\r\n")
            }
            socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
            val answer = socket.getInputStream().readAllBytes()
            val split = String(answer, Charsets.ISO_8859_1).indexOf("\r\n\r\n")
            val lines = String(answer, 0, split, Charsets.ISO_8859_1).split("\r\n")
            val status = lines[0].split(' ')[1].toInt()
            val responseHeaders = lines.drop(1).groupBy({ it.substringBefore(':').trim() }, { it.substringAfter(':').trim() })
            val response = SpecResponse(status, responseHeaders, answer.copyOfRange(split + 4, answer.size))
            val request = SpecRequest(method, path, headers = headers.toMap())
            if (OpenApiSpec.api.find(method, path) != null) {
                assertEquals(emptyList(), OpenApiSpec.api.checkResponse(request, response), "$method $path")
            }
            return response
        }
    }

    fun local(vararg headers: Pair<String, String>) = arrayOf("Host" to "127.0.0.1:$port", *headers)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("DATABASE_URL") { TestDatabase.fresh() }
        }
    }
}

@TestPropertySource(properties = ["ARCHIVE_DEV_ACCOUNT=owner@example.com:owner"])
class OwnerSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `a browser on this machine is signed in as the configured account`() {
        val me = http.get("/api/me")
        assertEquals(200, me.status)
        assertEquals("""{"account":{"sub":"dev:owner@example.com","email":"owner@example.com","role":"owner"}}""", me.text)
        assertEquals(200, raw("GET", "/api/me", "Host" to "localhost:$port").status)
        assertEquals(200, http.get("/api/status").status)
    }

    @Test
    fun `a DNS-rebound Host or a request through a proxy is refused with 401`() {
        val refusals = listOf(
            arrayOf("Host" to "evil.example:$port"),
            arrayOf("Host" to "127.0.0.1.evil.example"),
            local("X-Forwarded-For" to "203.0.113.9"),
            local("X-Forwarded-Host" to "evil.example"),
            local("Forwarded" to "for=203.0.113.9"),
            local("CF-Connecting-IP" to "203.0.113.9"),
            local("X-Real-IP" to "203.0.113.9"),
            local("Via" to "1.1 proxy"),
            arrayOf(),
        )
        for (headers in refusals) {
            for (path in listOf("/api/me", "/api/status", "/api/folders")) {
                val answer = raw("GET", path, *headers)
                assertEquals(401, answer.status, "$path ${headers.toList()}")
                assertEquals("unauthenticated", answer.errorCode())
                assertEquals("no-store", answer.header("Cache-Control"))
            }
        }
        assertEquals(200, raw("GET", "/api/health", "Host" to "evil.example").status)
    }

    @Test
    fun `state-changing requests with a missing, foreign, null or near-miss Origin are refused before sign-in`() {
        val refusedOrigins = listOf(
            null,
            "null",
            "https://evil.example",
            "http://127.0.0.1:4301",
            "http://localhost:4300",
            "https://127.0.0.1:4300",
            "${TestAccounts.WEB_ORIGIN}/",
            "${TestAccounts.WEB_ORIGIN}.evil.example",
            "HTTP://127.0.0.1:4300",
        )
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
            for (origin in refusedOrigins) {
                val headers = if (origin == null) local() else local("Origin" to origin)
                val answer = raw(method, "/api/folders/x", *headers)
                assertEquals(403, answer.status, "$method $origin")
                assertEquals("origin_refused", answer.errorCode(), "$method $origin")
            }
            val twice = raw(method, "/api/folders/x", *local("Origin" to TestAccounts.WEB_ORIGIN, "Origin" to TestAccounts.WEB_ORIGIN))
            assertEquals("origin_refused", twice.errorCode(), "$method with two Origins")
        }
    }

    @Test
    fun `a cross-site form post is refused whatever its content type`() {
        for (contentType in listOf("application/x-www-form-urlencoded", "multipart/form-data; boundary=x", "text/plain")) {
            val answer = raw(
                "POST",
                "/api/uploads",
                *local("Origin" to "https://evil.example", "Content-Type" to contentType, "Sec-Fetch-Site" to "cross-site", "Content-Length" to "0"),
            )
            assertEquals(403, answer.status, contentType)
            assertEquals("origin_refused", answer.errorCode())
        }
    }

    @Test
    fun `sign-in routes sit behind the Origin check too, since sign-out is a POST`() {
        val answer = raw("POST", "/api/auth/sign-out", *local("Content-Length" to "0"))
        assertEquals(403, answer.status)
        assertEquals("origin_refused", answer.errorCode())
    }

    @Test
    fun `with the app's Origin the request goes on to the routes`() {
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) {
            val answer = raw(method, "/api/no-such-route", *local("Origin" to TestAccounts.WEB_ORIGIN, "Content-Length" to "0"))
            assertEquals(404, answer.status, method)
            assertEquals("not_found", answer.errorCode())
        }
    }

    @Test
    fun `reads need no Origin`() {
        assertEquals(200, raw("GET", "/api/me", *local()).status)
        assertNull(raw("GET", "/api/me", *local("Origin" to "https://evil.example")).header("Access-Control-Allow-Origin"))
    }

    @Test
    fun `with local sign-in the sign-in routes say sign-in isn't set up, and sign-out clears the cookies`() {
        for (path in listOf(SignInRoutes.START, "${SignInRoutes.CALLBACK}?code=x&state=y&iss=z")) {
            val answer = http.get(path)
            assertEquals(303, answer.status, path)
            assertEquals(SignInController.UNAVAILABLE, answer.header("Location"))
        }
        val signOut = http.post(SignInRoutes.SIGN_OUT, headers = mapOf("Origin" to TestAccounts.WEB_ORIGIN))
        assertEquals(204, signOut.status)
        assertEquals(Cookies.clearAll(), signOut.headerValues("Set-Cookie"))
        assertEquals(200, http.get("/api/me").status)
    }
}

/** Its own app (its own account), so its first refusal is the one it sends. */
@TestPropertySource(properties = ["ARCHIVE_DEV_ACCOUNT=refusals@example.com:owner"])
@ExtendWith(OutputCaptureExtension::class)
class RefusalLogSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `the first refusal is logged with its kind, never the Host it came with`(output: CapturedOutput) {
        val marker = "devmark" + UUID.randomUUID().toString().take(8)
        assertEquals(401, raw("GET", "/api/me", "Host" to "$marker.example:$port").status)
        assertTrue("Local sign-in refused a request because its Host isn't a loopback name." in output.all, output.all)
        assertFalse(marker in output.all, "the log holds the Host the request came with")
    }
}

@TestPropertySource(properties = ["ARCHIVE_DEV_ACCOUNT=premium@example.com:premium"])
class PremiumSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `a premium account gets in`() {
        val me = http.get("/api/me")
        assertEquals(200, me.status)
        assertEquals("premium", me.json().path("account").path("role").asString())
    }
}

@TestPropertySource(properties = ["ARCHIVE_DEV_ACCOUNT=member@example.com:member"])
class MemberSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `a member is signed in but refused with 403`() {
        for (path in listOf("/api/me", "/api/status", "/api/folders", "/api/people")) {
            val answer = raw("GET", path, *local())
            assertEquals(403, answer.status, path)
            assertEquals("forbidden", answer.errorCode())
        }
        val write = raw("POST", "/api/folders", *local("Origin" to TestAccounts.WEB_ORIGIN, "Content-Type" to "application/json", "Content-Length" to "0"))
        assertEquals(403, write.status)
        assertEquals("forbidden", write.errorCode())
        assertEquals(200, http.get("/api/health").status)
    }
}

/** A profile name alone never signs anyone in. */
@TestPropertySource(properties = ["spring.profiles.active=dev,test,local"])
class ProfileSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `dev and test profiles without ARCHIVE_DEV_ACCOUNT refuse everyone`() {
        val answer = http.get("/api/me")
        assertEquals(401, answer.status)
        assertEquals("unauthenticated", answer.errorCode())
    }
}

/** A server that would take callers' addresses from forwarded headers gets no local sign-in at all. */
@TestPropertySource(properties = ["ARCHIVE_DEV_ACCOUNT=owner@example.com:owner", "server.forward-headers-strategy=native"])
class ForwardedStrategySignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `even a direct request from this machine is refused`() {
        val answer = http.get("/api/me")
        assertEquals(401, answer.status)
        assertEquals("unauthenticated", answer.errorCode())
    }
}

/**
 * Tomcat's remote-IP settings add its RemoteIpValve even with the strategy
 * none. Behind a proxy on this machine that appends the client's address to
 * X-Forwarded-For, the valve would take the client's own "127.0.0.1" entry as
 * its address whenever the appended one is on its internal-proxies list.
 */
@TestPropertySource(
    properties = [
        "ARCHIVE_DEV_ACCOUNT=owner@example.com:owner",
        "server.forward-headers-strategy=none",
        "server.tomcat.remoteip.remote-ip-header=x-forwarded-for",
    ],
)
class RemoteIpSignInHttpTest : LocalSignInHttpTest() {
    @Test
    fun `a forwarded loopback address is refused, and so is a direct request`() {
        for (headers in listOf(
            local("X-Forwarded-For" to "127.0.0.1, 127.0.0.2"),
            local("X-Forwarded-For" to "127.0.0.1"),
            local(),
        )) {
            val answer = raw("GET", "/api/me", *headers)
            assertEquals(401, answer.status, headers.toList().toString())
            assertEquals("unauthenticated", answer.errorCode())
        }
    }
}
