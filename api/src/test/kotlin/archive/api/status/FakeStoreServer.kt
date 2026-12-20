package archive.api.status

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertTrue

/**
 * A store on 127.0.0.1 that answers /health and counts the requests. on: the
 * real answer. down: a gateway's HTML error page. hang: takes the request and
 * never answers, and counts when the caller hangs up.
 */
class FakeStoreServer : AutoCloseable {
    enum class Mode { ON, DOWN, HANG }

    @Volatile
    var mode = Mode.ON
    val hits = AtomicInteger()
    private val hungUp = Semaphore(0)
    private val asked = Semaphore(0)
    private val server = ServerSocket(0, 200, InetAddress.getLoopbackAddress())
    val url = "http://127.0.0.1:${server.localPort}"

    init {
        Thread.ofVirtual().name("fake-store").start {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                Thread.ofVirtual().start { socket.use(::serve) }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = socket.getInputStream()
        val requestLine = readHead(input) ?: return
        if (!requestLine.startsWith("GET /health ")) {
            answer(socket, "404 Not Found", "text/plain", "")
            return
        }
        hits.incrementAndGet()
        asked.release()
        when (mode) {
            Mode.ON -> answer(socket, "200 OK", "application/json", """{"status":"ok"}""")
            Mode.DOWN -> answer(socket, "502 Bad Gateway", "text/html", "<html>Bad gateway</html>")
            Mode.HANG -> {
                try {
                    while (input.read() != -1) {
                        continue
                    }
                } catch (_: IOException) {
                }
                hungUp.release()
            }
        }
    }

    /** The request line, after reading the whole head; null if the caller left first. */
    private fun readHead(input: InputStream): String? {
        val head = StringBuilder()
        while (!head.endsWith("\r\n\r\n")) {
            val next = runCatching { input.read() }.getOrDefault(-1)
            if (next == -1) {
                return null
            }
            head.append(next.toChar())
        }
        return head.toString().substringBefore("\r\n")
    }

    private fun answer(socket: Socket, status: String, type: String, body: String) {
        val bytes = body.toByteArray()
        val head = "HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        try {
            socket.getOutputStream().write(head.toByteArray() + bytes)
            socket.getOutputStream().flush()
        } catch (_: IOException) {
        }
    }

    fun awaitRequest() = assertTrue(asked.tryAcquire(5, TimeUnit.SECONDS), "the store was never asked")

    fun awaitHangUp() = assertTrue(hungUp.tryAcquire(5, TimeUnit.SECONDS), "the caller never hung up on the store")

    fun reset() {
        mode = Mode.ON
        hits.set(0)
        asked.drainPermits()
        hungUp.drainPermits()
    }

    override fun close() = server.close()
}
