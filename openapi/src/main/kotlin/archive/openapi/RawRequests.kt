package archive.openapi

import java.net.InetAddress
import java.net.Socket

/**
 * Requests sent byte for byte, for what Tomcat (or Spring Security's
 * firewall) refuses before the app's own filters run: no client library
 * would send most of them as written.
 */
object RawRequests {
    /** headers: lower-case names; a name sent more than once has its values joined with ", ", as HTTP reads them. */
    data class Answer(val status: Int, val headers: Map<String, String>, val body: String)

    /** The header lines of an answer's head, each value kept. */
    fun headersOf(lines: List<String>): Map<String, String> =
        lines.filter { ':' in it }
            .groupBy({ it.substringBefore(':').trim().lowercase() }, { it.substringAfter(':').trim() })
            .mapValues { (_, values) -> values.joinToString(", ") }

    fun send(port: Int, request: String): Answer {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 20_000
            socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            val text = socket.getInputStream().readAllBytes().toString(Charsets.ISO_8859_1)
            val head = text.substringBefore("\r\n\r\n")
            val lines = head.split("\r\n")
            return Answer(lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0, headersOf(lines.drop(1)), text.substringAfter("\r\n\r\n", ""))
        }
    }

    fun get(path: String, headers: String = "Host: x\r\n") = "GET $path HTTP/1.1\r\n${headers}Connection: close\r\n\r\n"

    /** What to call it, and the request: each refused before any filter of the app sees it. under: a route's path. */
    fun earlyRefusals(under: String): Map<String, String> = mapOf(
        "an encoded slash" to get("$under/..%2f..%2fetc"),
        "an encoded slash in capitals" to get("$under/a%2Fb"),
        "a bad escape" to get("$under/%zz"),
        "dot segments" to get("$under/../../etc"),
        "encoded dot segments" to get("$under/%2e%2e/x"),
        "an encoded NUL" to get("$under/a%00b"),
        "an encoded backslash" to get("$under/a%5cb"),
        "a backslash" to get("$under/a\\b"),
        "a semicolon" to get("$under/a;x=y"),
        "a bad escape in a path parameter" to get("$under;x=%zz/a"),
        "a cut-off escape in a path parameter" to get("$under/a;x=%"),
        "a bad escape in a path parameter with no name" to get("$under;%zz"),
        "a double slash" to get("/$under"),
        "an encoded percent" to get("$under/a%25b"),
        "a fragment" to get("$under#x"),
        "a control character" to get("$under/a\u0001b"),
        "a header over the limit" to get(under, "Host: x\r\nX-Big: ${"a".repeat(20_000)}\r\n"),
        "a header name with a space" to get(under, "Host: x\r\nBad Name: y\r\n"),
        "a Host with a space" to get(under, "Host: a b\r\n"),
        "two Hosts" to get(under, "Host: x\r\nHost: y\r\n"),
        "no Host" to get(under, ""),
        "a method that isn't a token" to "G(T $under HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        "TRACE" to "TRACE $under HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n",
        "an unknown HTTP version" to "GET $under HTTP/9.9\r\nHost: x\r\nConnection: close\r\n\r\n",
        "CONNECT" to "CONNECT x.example:443 HTTP/1.1\r\nHost: x.example:443\r\nConnection: close\r\n\r\n",
        "an unknown Transfer-Encoding" to "POST $under HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\nConnection: close\r\n\r\n",
    )
}
