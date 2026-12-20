package archive.api

import archive.api.config.ApiConfig
import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.openapi.LongChunkedBody
import archive.openapi.RawRequests
import archive.openapi.RequestCheck
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.tomcat.TomcatWebServer
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.web.filter.FormContentFilter
import org.springframework.web.multipart.MultipartResolver
import java.net.InetAddress
import java.net.URI
import java.net.Socket
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The api's shell: what holds for every route. */
@ExtendWith(OutputCaptureExtension::class)
class AppHttpTest : ApiHttpTest() {
    @Autowired
    lateinit var context: ServletWebServerApplicationContext

    @Autowired
    lateinit var config: ApiConfig

    @Autowired
    lateinit var jdbc: JdbcClient

    @Test
    fun `health answers without sign-in, exactly ok, with security headers and no caching`() {
        val response = http.get("/api/health")
        assertEquals(200, response.status)
        assertEquals("""{"status":"ok"}""", response.text)
        assertEquals("no-store", response.header("Cache-Control"))
        assertEquals("nosniff", response.header("X-Content-Type-Options"))
        assertEquals("no-referrer", response.header("Referrer-Policy"))
        assertEquals("DENY", response.header("X-Frame-Options"))
        assertEquals("default-src 'none'; frame-ancestors 'none'", response.header("Content-Security-Policy"))
        assertNull(response.header("Server"))
        assertNull(response.header("X-Powered-By"))
        assertNull(response.header("Set-Cookie"))
    }

    @Test
    fun `state-changing requests need exactly one allowed Origin`() {
        val body = """{"parentId":"00000000-0000-4000-8000-000000000001","name":"Trips"}"""
        val missing = http.post("/api/folders", body)
        assertEquals(403, missing.status)
        assertEquals("origin_refused", missing.errorCode())
        val foreign = http.post("/api/folders", body, mapOf("Origin" to "https://elsewhere.example"))
        assertEquals("origin_refused", foreign.errorCode())
        val allowed = http.post("/api/folders", body, mapOf("Origin" to TestAccounts.WEB_ORIGIN))
        assertEquals(401, allowed.status)
        val deleted = http.delete("/api/assets/00000000-0000-4000-8000-000000000009")
        assertEquals("origin_refused", deleted.errorCode())
    }

    @Test
    fun `unknown paths answer a generic JSON error, never a server page`() {
        val outside = http.raw("GET", "/nothing-here")
        assertEquals(404, outside.status)
        assertEquals("""{"error":{"code":"not_found","message":"Not found."}}""", outside.text)
        assertEquals(401, http.raw("GET", "/api/nothing-here").status)
        val wrongMethod = http.raw("PUT", "/api/health")
        assertEquals("origin_refused", wrongMethod.errorCode())
        assertFalse("Tomcat" in wrongMethod.text || "Spring" in wrongMethod.text)
    }

    @Test
    fun `a request for the error page itself is an unknown path`() {
        val direct = http.raw("GET", "/error")
        assertEquals(404, direct.status)
        assertEquals("""{"error":{"code":"not_found","message":"Not found."}}""", direct.text)
    }

    @Test
    fun `a malformed request gets no server details`() {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.getOutputStream().write("GET /api/%zz HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray())
            val answer = socket.getInputStream().readAllBytes().decodeToString()
            assertTrue(answer.startsWith("HTTP/1.1 4"), answer)
            for (word in listOf("Tomcat", "Apache", "Spring", "java", "Exception")) {
                assertFalse(word in answer, "the answer names $word: $answer")
            }
        }
    }

    @Test
    fun `the listener is bound to loopback only`() {
        assertEquals("127.0.0.1", config.host)
        val server = context.webServer as TomcatWebServer
        val address = server.tomcat.connector.getProperty("address") as InetAddress
        assertTrue(address.isLoopbackAddress, address.toString())
    }

    @Test
    fun `a form body sent with no account or Origin is refused before anything reads it`() {
        val form = mapOf("Content-Type" to "application/x-www-form-urlencoded")
        val folder = "/api/folders/00000000-0000-4000-8000-000000000001"
        for ((method, path) in listOf("PATCH" to folder, "DELETE" to folder, "PUT" to "$folder/tags", "POST" to "/api/folders")) {
            val result = LongChunkedBody.send(port, method, path, form)
            assertFalse(result.finished, "$method $path: the server read the whole ${result.sent} bytes")
            assertEquals(403, result.status, "$method $path")
        }
    }

    @Test
    fun `nothing parses forms or multipart bodies, and there is no built-in user`() {
        assertTrue(context.getBeansOfType(FormContentFilter::class.java).isEmpty())
        assertTrue(context.getBeansOfType(MultipartResolver::class.java).isEmpty())
        assertTrue(context.getBeansOfType(UserDetailsService::class.java).isEmpty())
        assertEquals(64 * 1024, (context.webServer as TomcatWebServer).tomcat.connector.maxPostSize)
    }

    @Test
    fun `a request the spec refuses is refused`() {
        val response = http.post(
            "/api/folders",
            """{"parentId":"00000000-0000-4000-8000-000000000001","name":"Trips","extra":1}""",
            TestAccounts.headers(TestAccounts.OWNER, origin = true),
            check = RequestCheck.INVALID,
        )
        assertTrue(response.status >= 400, response.toString())
    }

    @Test
    fun `Tomcat's own refusals are 4xx, never its 501 or 505, and carry the headers every answer has`() {
        val every = EVERY_ANSWER
        val health = RawRequests.send(port, RawRequests.get("/api/health"))
        assertEquals(200, health.status)
        assertEquals(every, health.headers.filterKeys { it in every })
        for ((what, request) in RawRequests.earlyRefusals("/api/folders")) {
            val answer = RawRequests.send(port, request)
            assertTrue(answer.status in 400..499, "$what answered ${answer.status}")
            assertTrue(answer.body.startsWith("""{"error":{"code":"""), "$what: ${answer.body}")
            assertEquals(every, answer.headers.filterKeys { it in every }, what)
        }
    }

    @Test
    fun `a header the firewall refuses is a 400 before any route runs, with every header, and isn't logged`(output: CapturedOutput) {
        // NEL, a C1 control character: Tomcat takes it in a header, Spring Security's firewall refuses it when read.
        val nel = "\u0085"
        val account = "Host: x\r\n${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\r\nOrigin: ${TestAccounts.WEB_ORIGIN}\r\n"
        val body = """{"parentId":"00000000-0000-4000-8000-000000000001","name":"refusedmark"}"""
        fun create(headers: String) =
            "POST /api/folders HTTP/1.1\r\n$account${headers}Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        val cases = mapOf(
            "Content-Type" to create("Content-Type: application/json$nel\r\n"),
            "Accept, on a POST" to create("Content-Type: application/json\r\nAccept: application/json$nel\r\n"),
            "Accept" to RawRequests.get("/api/folders", "${account}Accept: application/json$nel\r\n"),
            "a header nothing reads" to RawRequests.get("/api/folders", "${account}X-Note: a$nel\r\n"),
        )
        for ((what, request) in cases) {
            val answer = RawRequests.send(port, request)
            assertEquals(400, answer.status, "$what: $answer")
            assertEquals("""{"error":{"code":"invalid_request","message":"Check what you sent."}}""", answer.body, what)
            assertEquals(EVERY_ANSWER, answer.headers.filterKeys { it in EVERY_ANSWER }, what)
        }
        val folders = http.get("/api/folders", TestAccounts.headers(TestAccounts.OWNER))
        assertEquals(200, folders.status)
        assertFalse("refusedmark" in folders.text, "a refused request made its folder: ${folders.text}")
        for (logged in listOf("refusedmark", "RequestRejectedException", "Unhandled api error")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `what Tomcat refuses for a control character is a 400 with every header, and neither it nor a cookie Tomcat can't read is logged, at INFO or DEBUG`(output: CapturedOutput) {
        val owner = "${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\r\n"
        val refused = mapOf(
            "Authorization" to RawRequests.get("/api/folders", "Host: x\r\n${owner}Authorization: Bearer tokenmark.abc.def\u0001\r\n"),
            "Cookie" to RawRequests.get("/api/folders", "Host: x\r\n${owner}Cookie: session=cookiemark\u0007\r\n"),
            "the account header" to RawRequests.get("/api/folders", "Host: x\r\n${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\u001faccountmark\r\n"),
            "Origin" to "POST /api/folders HTTP/1.1\r\nHost: x\r\n${owner}Origin: ${TestAccounts.WEB_ORIGIN}\u0002originmark\r\n" +
                "Content-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
        )
        atInfoThenDebug("org.apache") {
            for ((what, request) in refused) {
                val answer = RawRequests.send(port, request)
                assertEquals(400, answer.status, "$what: $answer")
                assertEquals("""{"error":{"code":"invalid_request","message":"Check what you sent."}}""", answer.body, what)
                assertEquals(EVERY_ANSWER, answer.headers.filterKeys { it in EVERY_ANSWER }, what)
            }
            val unreadable = RawRequests.get("/api/health", "Host: x\r\nCookie: session=sessionmark\"x\"\r\n")
            assertEquals(200, RawRequests.send(port, unreadable).status)
            // Tomcat's Parameters logs a query or form part with no '=' whole at DEBUG.
            assertEquals(200, RawRequests.send(port, RawRequests.get("/api/people?partmark", "Host: x\r\n$owner")).status)
            val form = "POST /api/folders HTTP/1.1\r\nHost: x\r\n${owner}Origin: ${TestAccounts.WEB_ORIGIN}\r\n" +
                "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 8\r\nConnection: close\r\n\r\nformmark"
            assertEquals(400, RawRequests.send(port, form).status)
        }
        val marks = listOf("tokenmark", "cookiemark", "accountmark", "originmark", "sessionmark", "partmark", "formmark")
        for (logged in marks + listOf("HTTP request header", "cookie header")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `a form body the firewall or Tomcat refuses is a 400 (413 past the limit) with every header, and isn't logged`(output: CapturedOutput) {
        // Spring reads a POSTed form's parameters for any @RequestBody route, before the route's own checks run.
        val head = "POST /api/folders HTTP/1.1\r\nHost: x\r\n${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\r\n" +
            "Origin: ${TestAccounts.WEB_ORIGIN}\r\nContent-Type: application/x-www-form-urlencoded\r\n"
        fun form(body: String) = "${head}Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
        val big = "a=" + "formmark".repeat(9_000)
        val cases = mapOf(
            "a name the firewall refuses (NEL)" to (form("formmark%C2%85=1") to 400),
            "a bad escape" to (form("grant=formmark%zz") to 400),
            "a part with no name" to (form("=formmark") to 400),
            "too many parts" to (form((0..1_100).joinToString("&") { "p$it=formmark" }) to 400),
            "a chunked form over the limit" to
                ("${head}Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n${Integer.toHexString(big.length)}\r\n$big\r\n0\r\n\r\n" to 413),
        )
        for ((what, case) in cases) {
            val (request, status) = case
            val answer = RawRequests.send(port, request)
            assertEquals(status, answer.status, "$what: $answer")
            assertTrue(answer.body.startsWith("""{"error":{"code":"""), "$what: ${answer.body}")
            assertEquals(EVERY_ANSWER, answer.headers.filterKeys { it in EVERY_ANSWER }, what)
        }
        for (logged in listOf("formmark", "InvalidParameterException", "RequestRejectedException", "Unhandled api error")) {
            assertFalse(logged in output.all, "the log holds $logged: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `a cookie in raw UTF-8 or with a C1 control changes nothing, since the api reads only its own`() {
        // Browsers send a host's cookies as they are; Tomcat reads UTF-8 bytes as ISO-8859-1, so the euro sign has a C1 control.
        val owner = "Host: x\r\n${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\r\n"
        for (cookie in listOf("theme=\u00e2\u0082\u00ac", "a=b\u0085")) {
            val list = RawRequests.send(port, RawRequests.get("/api/folders", "${owner}Cookie: $cookie\r\n"))
            assertEquals(200, list.status, "$cookie: $list")
            val body = """{"parentId":"00000000-0000-4000-8000-000000000001","name":"Cookie ${UUID.randomUUID()}"}"""
            val create = RawRequests.send(
                port,
                "POST /api/folders HTTP/1.1\r\n${owner}Origin: ${TestAccounts.WEB_ORIGIN}\r\nCookie: $cookie\r\n" +
                    "Content-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body",
            )
            assertEquals(201, create.status, "$cookie: $create")
        }
    }

    @Test
    fun `a path no route serves is a 404 and isn't logged, also with Spring at DEBUG`(output: CapturedOutput) {
        val owner = TestAccounts.headers(TestAccounts.OWNER)
        atInfoThenDebug("org.springframework") {
            for (path in listOf("/pathmark", "/pathmark/", "/api/me/pathmark/", "/api/folders/pathmark/assets/")) {
                val answer = http.raw("GET", path, headers = owner)
                assertEquals(404, answer.status, path)
                assertEquals("""{"error":{"code":"not_found","message":"Not found."}}""", answer.text, path)
            }
        }
        assertFalse("pathmark" in output.all, "the log holds the path: ${output.all.takeLast(2000)}")
    }

    @Test
    fun `a database error's message holds no row values, so a logged one can't hold what was sent`() {
        val name = "rowmark ${UUID.randomUUID()}"
        fun insert() = jdbc.sql("insert into folders (parent_id, name, visibility, owner_sub) values (:parent, :name, 'public', 'x')")
            .param("parent", UUID.fromString("00000000-0000-4000-8000-000000000001"))
            .param("name", name)
            .update()
        insert()
        val error = assertFailsWith<DataAccessException> { insert() }
        val messages = generateSequence(error as Throwable) { it.cause }.map { it.message.orEmpty() }.toList()
        assertTrue(messages.any { "folders_sibling_name" in it }, messages.toString())
        assertFalse(messages.any { "rowmark" in it }, messages.toString())
    }

    @Test
    fun `the pool prepares nothing on the server and lets go of idle connections, for Neon's pooler`() {
        val pool = context.getBean(HikariDataSource::class.java)
        assertEquals("0", pool.dataSourceProperties.getProperty("prepareThreshold"))
        assertEquals(0, pool.minimumIdle)
        assertEquals(10_000, pool.idleTimeout)
        assertEquals(5, pool.maximumPoolSize)
    }

    @Test
    fun `Flyway's lines name neither the database's host nor its name`(output: CapturedOutput) {
        val pool = context.getBean(HikariDataSource::class.java)
        val url = URI(pool.jdbcUrl.removePrefix("jdbc:"))
        Flyway.configure().dataSource(pool).locations("classpath:db/migration").load().migrate()
        for (mark in listOf(url.path.removePrefix("/"), "${url.host}:${url.port}", "jdbc:postgresql")) {
            assertFalse(mark in output.all, "the log holds $mark: ${output.all.takeLast(2000)}")
        }
    }

    @Test
    fun `OPTIONS star, which Tomcat answers itself, says only which methods there are`() {
        val answer = RawRequests.send(port, "OPTIONS * HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertEquals(200, answer.status)
        assertEquals("", answer.body)
        assertEquals("GET, HEAD, POST, PUT, DELETE, OPTIONS", answer.headers["allow"])
        assertTrue(answer.headers.keys.all { it in setOf("allow", "content-length", "date", "connection") }, answer.headers.toString())
    }
}
