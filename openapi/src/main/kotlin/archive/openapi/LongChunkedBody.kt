package archive.openapi

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Sends one request with a chunked body of [total] bytes, as fast as the
 * server takes it, to show whether anything reads a body the app never asked
 * for. finished: the server took every byte. status: its answer, if one came.
 */
object LongChunkedBody {
    data class Result(val sent: Long, val finished: Boolean, val status: Int?)

    fun send(port: Int, method: String, path: String, headers: Map<String, String>, total: Long = 64L shl 20): Result {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 20_000
            val out = socket.getOutputStream()
            val head = buildString {
                append("$method $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nTransfer-Encoding: chunked\r\n")
                for ((name, value) in headers) {
                    append("$name: $value\r\n")
                }
                append("\r\n")
            }
            out.write(head.toByteArray())
            out.flush()
            val sent = AtomicLong()
            val finished = AtomicBoolean(false)
            val writer = Thread.ofVirtual().start {
                val chunk = ByteArray(64 * 1024) { 'a'.code.toByte() }
                val frame = "${Integer.toHexString(chunk.size)}\r\n".toByteArray()
                try {
                    while (sent.get() < total) {
                        out.write(frame)
                        out.write(chunk)
                        out.write("\r\n".toByteArray())
                        sent.addAndGet(chunk.size.toLong())
                    }
                    out.write("0\r\n\r\n".toByteArray())
                    out.flush()
                    finished.set(true)
                } catch (_: IOException) {
                }
            }
            val status = try {
                statusOf(socket.getInputStream())
            } catch (_: IOException) {
                null
            }
            socket.close()
            writer.join(20_000)
            return Result(sent.get(), finished.get(), status)
        }
    }

    private fun statusOf(input: InputStream): Int? {
        val line = StringBuilder()
        while (true) {
            val next = input.read()
            if (next < 0 || next == '\n'.code) {
                break
            }
            line.append(next.toChar())
        }
        return line.split(' ').getOrNull(1)?.toIntOrNull()
    }
}
