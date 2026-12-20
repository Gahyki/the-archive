package archive.api.storeclient

import archive.api.contract.ErrorCode
import archive.api.testing.TestJson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How the api calls the store and reads its answers, against a fake store on loopback. */
class HttpStoreClientTest {
    private val blobId = "0123456789abcdef0123456789abcdef"

    private companion object {
        /** The app's calls each pass their own timeout. */
        val TIMEOUT: Duration = Duration.ofSeconds(10)
    }

    private fun <T> withStore(handle: (HttpExchange) -> Unit, use: (String) -> T): T {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        try {
            return use("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun <T> withStore(status: Int, type: String, body: String, use: (HttpStoreClient) -> T): T =
        withStore({ it.answer(status, type, body) }) { url -> use(client(url)) }

    private fun HttpExchange.answer(status: Int, type: String, body: String) {
        responseHeaders.add("Content-Type", type)
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun client(url: String) = HttpStoreClient("http://store.example", url, TestJson.mapper)

    @Test
    fun `health reads the store's answer`() {
        withStore({ it.answer(200, "application/json", """{"status":"ok"}""") }) { url ->
            client(url).health(TIMEOUT)
            assertEquals("http://store.example", client(url).publicUrl)
        }
    }

    @Test
    fun `blob info is read into the store's contract`() {
        val info = """{"blobId":"$blobId","kind":"video","mime":"video/quicktime","size":10,"capturedOn":{"year":2019,"month":7,"day":4},
            "derivative":"pending","renditions":{"original":{"mime":"video/quicktime","size":10}}}"""
        withStore({ it.answer(200, "application/json", info) }) { url ->
            val blob = client(url).blobInfo(blobId, "g", TIMEOUT)
            assertEquals("pending", blob.derivative.wire)
            assertEquals(2019, blob.capturedOn?.year)
            assertNull(blob.renditions.display)
        }
    }

    @Test
    fun `a refusal carries the store's status and error code, and the grant goes as a Bearer header`() {
        var seen: String? = null
        withStore({ exchange ->
            seen = exchange.requestHeaders.getFirst("Authorization")
            exchange.answer(401, "application/json", """{"error":{"code":"grant_refused","message":"No."}}""")
        }) { url ->
            val error = assertFailsWith<StoreRequestException> { client(url).deleteBlob(blobId, "token-1", TIMEOUT) }
            assertEquals(401, error.status)
            assertEquals(ErrorCode.GRANT_REFUSED, error.code)
        }
        assertEquals("Bearer token-1", seen)
    }

    @Test
    fun `no answer at all has a null status`() {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val error = assertFailsWith<StoreRequestException> { client("http://127.0.0.1:$closedPort").health(TIMEOUT) }
        assertNull(error.status)
    }

    @Test
    fun `an answer that isn't the contract is an error, not a pass`() {
        withStore({ it.answer(200, "text/html", "<html>sign in</html>") }) { url ->
            assertFailsWith<StoreRequestException> { client(url).health(TIMEOUT) }
        }
        val pathAsId = """{"blobId":"../x","kind":"pdf","mime":"application/pdf","size":1,"capturedOn":null,
            "derivative":"not-needed","renditions":{"original":{"mime":"application/pdf","size":1}}}"""
        withStore({ it.answer(200, "application/json", pathAsId) }) { url ->
            assertFailsWith<StoreRequestException> { client(url).blobInfo(blobId, "g", TIMEOUT) }
        }
        withStore({ it.answer(302, "text/html", "") }) { url ->
            assertEquals(302, assertFailsWith<StoreRequestException> { client(url).health(TIMEOUT) }.status)
        }
    }

    @Test
    fun `a store that sends headers and then trickles its body is cut short by the same timeout`() {
        withStore({ exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 100)
            try {
                repeat(100) {
                    exchange.responseBody.write(' '.code)
                    exchange.responseBody.flush()
                    Thread.sleep(200)
                }
            } catch (_: IOException) {
            }
        }) { url ->
            val started = System.nanoTime()
            val error = assertFailsWith<StoreRequestException> { client(url).health(Duration.ofMillis(500)) }
            assertNull(error.status)
            val took = (System.nanoTime() - started) / 1_000_000
            assertTrue(took < 3_000, "the call took $took ms")
        }
    }

    @Test
    fun `an answer over 64 KiB is refused, not read whole`() {
        val padded = """{"status":"ok","padding":"${"a".repeat(1_000_000)}"}"""
        withStore({ exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 0)
            try {
                exchange.responseBody.write(padded.toByteArray())
            } catch (_: IOException) {
            }
        }) { url ->
            assertEquals(200, assertFailsWith<StoreRequestException> { client(url).health(TIMEOUT) }.status)
        }
    }

    @Test
    fun `a slow store is cut short by the timeout`() {
        withStore({ Thread.sleep(3_000) }) { url ->
            val started = System.nanoTime()
            val error = assertFailsWith<StoreRequestException> { client(url).blobInfo(blobId, "g", Duration.ofMillis(200)) }
            assertNull(error.status)
            assertTrue(System.nanoTime() - started < 2_000_000_000L)
        }
    }


    private fun info(capturedOn: String = "null", size: String = "10") =
        """{"blobId":"$blobId","kind":"image","mime":"image/jpeg","size":$size,"capturedOn":$capturedOn,
            "derivative":"not-needed","renditions":{"original":{"mime":"image/jpeg","size":10}}}"""

    @Test
    fun `a refusal with the store's ApiError carries its sentence, anything else a generic one`() {
        withStore(415, "application/json", """{"error":{"code":"unsupported_type","message":"That isn't a photo."}}""") { store ->
            val error = assertFailsWith<StoreRequestException> { store.completeUpload("u", "g", TIMEOUT) }
            assertEquals(ErrorCode.UNSUPPORTED_TYPE, error.code)
            assertEquals("That isn't a photo.", error.message)
        }
        withStore(415, "application/json", """{"error":{"code":"no_such_code","message":"Something internal."}}""") { store ->
            val error = assertFailsWith<StoreRequestException> { store.completeUpload("u", "g", TIMEOUT) }
            assertNull(error.code)
            assertEquals("The store answered 415.", error.message)
        }
        withStore(530, "text/html", "<html>The origin is off.</html>") { store ->
            val error = assertFailsWith<StoreRequestException> { store.completeUpload("u", "g", TIMEOUT) }
            assertEquals(530, error.status)
            assertNull(error.code)
            assertEquals("The store answered 530.", error.message)
        }
        withStore(409, "application/json", """{"error":{"code":"conflict","message":"${"x".repeat(1000)}"}}""") { store ->
            assertEquals(300, assertFailsWith<StoreRequestException> { store.completeUpload("u", "g", TIMEOUT) }.message?.length)
        }
    }

    @Test
    fun `a blob's date and size must be ones the contract allows`() {
        withStore(200, "application/json", info("""{"year":2010,"month":6,"day":15}""")) { store ->
            assertEquals(15, store.blobInfo(blobId, "g", TIMEOUT).capturedOn?.day)
        }
        for (bad in listOf(info("""{"year":2011,"month":2,"day":29}"""), info("""{"year":2010,"day":3}"""), info(size = "-1"))) {
            withStore(200, "application/json", bad) { store ->
                val error = assertFailsWith<StoreRequestException>(bad) { store.blobInfo(blobId, "g", TIMEOUT) }
                assertEquals(200, error.status)
                assertNull(error.code)
            }
        }
    }

    @Test
    fun `a timeout is told apart from a store that isn't there`() {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val refused = assertFailsWith<StoreRequestException> {
            HttpStoreClient("http://store.example", "http://127.0.0.1:$closedPort", TestJson.mapper).health(TIMEOUT)
        }
        assertNull(refused.status)
        assertFalse(refused.timedOut, refused.stackTraceToString())

        val unreachable = withFullListener { port ->
            val client = HttpStoreClient(
                "http://store.example",
                "http://127.0.0.1:$port",
                TestJson.mapper,
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(300)).build(),
            )
            assertFailsWith<StoreRequestException> { client.completeUpload("u", "g", Duration.ofSeconds(10)) }
        }
        assertNull(unreachable.status)
        assertTrue(causes(unreachable).any { it is HttpConnectTimeoutException }, unreachable.stackTraceToString())
        assertFalse(unreachable.timedOut, "a connect timeout is a store that isn't there")

        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/") { Thread.sleep(2_000) }
        server.start()
        try {
            val client = HttpStoreClient("http://store.example", "http://127.0.0.1:${server.address.port}", TestJson.mapper)
            val slow = assertFailsWith<StoreRequestException> { client.completeUpload("u", "g", Duration.ofMillis(200)) }
            assertNull(slow.status)
            assertTrue(slow.timedOut, slow.stackTraceToString())
        } finally {
            server.stop(0)
        }
    }

    private fun causes(error: Throwable) = generateSequence(error.cause) { it.cause }.toList()

    /** A loopback listener whose accept queue is full, so a new connection is never taken. */
    private fun <T> withFullListener(use: (Int) -> T): T {
        val fillers = mutableListOf<Socket>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            try {
                val address = InetSocketAddress(InetAddress.getLoopbackAddress(), listener.localPort)
                while (true) {
                    val filler = Socket()
                    fillers += filler
                    try {
                        filler.connect(address, 200)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    check(fillers.size < 20) { "The accept queue never filled." }
                }
                return use(listener.localPort)
            } finally {
                fillers.forEach(Socket::close)
            }
        }
    }
}
