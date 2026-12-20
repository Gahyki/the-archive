package archive.api

import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.openapi.OddRequests
import jakarta.servlet.Filter
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.core.Ordered
import tools.jackson.databind.json.JsonMapper
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.HexFormat
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A browser that stops reading a large answer and resets the connection (a cancelled fetch, a closed tab), at the
 * shipping log levels and with org.apache and org.springframework at DEBUG: nothing at WARN or ERROR, and nothing it
 * sent in the log. A small send buffer makes every reset land while the api is still writing. Its own app and database.
 */
@ExtendWith(OutputCaptureExtension::class)
class ResetAnswerHttpTest : ApiHttpTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class SmallSendBuffer {
        @Bean
        fun smallSendBuffer() = WebServerFactoryCustomizer<TomcatServletWebServerFactory> { factory ->
            factory.addConnectorCustomizers({ it.setProperty("socket.txBufSize", "4096") })
        }

        @Bean
        fun countFinished() = FilterRegistrationBean(
            Filter { request, response, chain ->
                try {
                    chain.doFilter(request, response)
                } finally {
                    finished.release()
                }
            },
        ).apply { order = Ordered.HIGHEST_PRECEDENCE }
    }

    private val marker = "resetmark" + HexFormat.of().formatHex(ByteArray(6).also(SecureRandom()::nextBytes))

    @Test
    fun `at the shipping log levels`(output: CapturedOutput) = resets(output)

    @Test
    fun `with org apache and org springframework at DEBUG`(output: CapturedOutput) =
        atDebug("org.apache", "org.springframework") { resets(output) }

    private fun resets(output: CapturedOutput) {
        val parent = createFolder(ROOT, "reset $marker")
        repeat(FOLDERS) { createFolder(parent, "$it ${marker.repeat(240 / marker.length)}") }
        val whole = http.get("/api/folders", TestAccounts.headers(TestAccounts.OWNER))
        assertEquals(200, whole.status)
        assertTrue(whole.text.length > 100_000, "the answer is far larger than what the buffers hold: ${whole.text.length}")

        val start = output.all.length
        finished.drainPermits()
        repeat(RESETS) {
            Socket().use { socket ->
                socket.receiveBufferSize = 2048
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port))
                socket.soTimeout = 10_000
                val request = "GET /api/folders HTTP/1.1\r\nHost: 127.0.0.1\r\n${TestAccounts.HEADER}: ${TestAccounts.OWNER.sub}\r\n" +
                    "X-Note: $marker\r\nConnection: close\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
                socket.getInputStream().readNBytes(1000)
                Thread.sleep(100)
                socket.setSoLinger(true, 0)
            }
        }
        assertTrue(finished.tryAcquire(RESETS, 20, TimeUnit.SECONDS), "the api finished every reset answer")
        val log = output.all.substring(start)
        val leaked = OddRequests.leaks(log, listOf(marker, parent, TestAccounts.OWNER.sub, TestAccounts.OWNER.email))
        val warnings = OddRequests.warnings(log)
        assertTrue(
            leaked.isEmpty() && warnings.isEmpty(),
            "the log holds what the caller sent or an id:\n" + leaked.joinToString("\n") + "\nthe resets are logged:\n" + warnings.joinToString("\n"),
        )
    }

    private fun createFolder(parentId: String, name: String): String {
        val response = http.post(
            "/api/folders",
            JSON.writeValueAsString(mapOf("parentId" to parentId, "name" to name)),
            TestAccounts.headers(TestAccounts.OWNER, origin = true),
        )
        assertEquals(201, response.status, response.toString())
        return JSON.readTree(response.text)["id"].asString()
    }

    companion object {
        const val ROOT = "00000000-0000-4000-8000-000000000001"
        const val FOLDERS = 300
        const val RESETS = 6
        val JSON: JsonMapper = JsonMapper.builder().build()

        /** One permit for each request the api finished, written out or not. */
        val finished = Semaphore(0)
    }
}
