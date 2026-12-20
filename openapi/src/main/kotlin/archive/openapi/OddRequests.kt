package archive.openapi

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException

/**
 * A broad corpus of malformed and odd requests, for the apps' OddRequestsHttpTest: control and non-ASCII characters
 * in every header, cookie, path, query and form part; bad escapes and encodings; parts with no '='; unknown paths
 * with and without a trailing slash; wrong methods; oversized headers and bodies; header values that fill the request
 * to just under Tomcat's limit; bad JSON; bad ranges; bad Host and Origin; odd protocols; OPTIONS *; bodies cut short;
 * text that says the client went away. Each request carries the marker in what the caller sends, so a test can show
 * none of it reaches the log or an answer's headers. Requests are ISO-8859-1 text, one character per byte on the wire
 * (RawRequests.send).
 */
class OddRequests(private val marker: String) {
    /**
     * allowed: the statuses it may answer. bare: Tomcat answers it itself, without the headers every answer has
     * (HTTP/0.9, OPTIONS *); one with a status line that has them fails, so a change in Tomcat shows. reset: the
     * request is sent, then the connection is reset without reading the answer (status 0).
     */
    data class Case(val name: String, val request: String, val allowed: Set<Int>, val bare: Boolean = false, val reset: Boolean = false)

    /**
     * A route as a caller reaches it, headers in order (Host first). ok: what it answers as sent. refusals: what a
     * bad value of one of its headers answers besides 400 (a grant 401, an Origin 403), and under "body" what a body
     * cut short or over 64 KiB does (the api's 413). json: whether it takes a
     * JSON body (bad JSON and form bodies are sent to it). served: the methods its path serves, which the method
     * cases leave out.
     */
    data class Route(
        val method: String,
        val path: String,
        val headers: List<Pair<String, String>> = listOf(HOST),
        val body: String? = null,
        val ok: Set<Int>,
        val refusals: Map<String, Set<Int>> = emptyMap(),
        val json: Boolean = false,
        val served: Set<String> = setOf(method),
    ) {
        val name = "$method $path"
    }

    fun request(method: String, target: String, headers: List<Pair<String, String>>, body: String?, version: String = "HTTP/1.1"): String =
        buildString {
            append("$method $target $version\r\n")
            for ((name, value) in headers) {
                append("$name: $value\r\n")
            }
            if (body != null && headers.none { it.first.equals("Content-Length", true) || it.first.equals("Transfer-Encoding", true) }) {
                append("Content-Length: ${body.length}\r\n")
            }
            append("Connection: close\r\n\r\n")
            body?.let(::append)
        }

    fun request(route: Route, headers: List<Pair<String, String>> = route.headers, body: String? = route.body, target: String = route.path) =
        request(route.method, target, headers, body)

    /** Every case for one route: its headers, cookies, path, query, method, sizes, Host, Origin and protocol. */
    fun forRoute(route: Route): List<Case> = ownCases(route) + pathCases(route) + methodCases(route)

    /** The cases on the route's own path and method. */
    private fun ownCases(route: Route): List<Case> =
        headerCases(route) + cookieCases(route) + queryCases(route) + sizeCases(route) + hostCases(route) +
            protocolCases(route) + rangeCases(route) + mediaTypeCases(route) + goneAwayCases(route) +
            if (route.json) jsonCases(route) + formCases(route) else emptyList()

    /** Each header, the route's own and the common ones, with each odd character in its value; odd header names. */
    fun headerCases(route: Route): List<Case> {
        val names = (route.headers.map { it.first } + COMMON_HEADERS).filter { !it.equals("Host", true) }.distinctBy { it.lowercase() }
        return buildList {
            for (name in names) {
                val original = route.headers.firstOrNull { it.first.equals(name, true) }?.second.orEmpty()
                for ((kind, bad) in TOMCAT_REFUSES) {
                    add(Case("$name with $kind", request(route, withHeader(route.headers, name, "$original$marker$bad")), setOf(400)))
                }
                val allowed = route.ok + 400 + route.refusals[name].orEmpty()
                for ((kind, odd) in TOMCAT_TAKES) {
                    add(Case("$name with $kind", request(route, withHeader(route.headers, name, "$original$marker$odd")), allowed))
                }
                add(Case("$name filling the request", filled(route, name, "$original$marker"), allowed))
            }
            for ((what, line) in listOf(
                "a name with a space" to "X $marker: 1",
                "a name with a C1 control" to "X-$marker\u0085: 1",
                "a name with UTF-8" to "X-$marker\u00e2\u0082\u00ac: 1",
                "a name with a colon only" to ": $marker",
                "a name with a control" to "X-$marker\u0001: 1",
                "a line with no colon" to "X-$marker",
            )) {
                val headers = route.headers.joinToString("") { "${it.first}: ${it.second}\r\n" }
                val text = "${route.method} ${route.path} HTTP/1.1\r\n$headers$line\r\n${bodyHeaders(route)}Connection: close\r\n\r\n${route.body.orEmpty()}"
                add(Case("a header: $what", text, setOf(400)))
            }
            add(Case("a folded header", request(route, route.headers + ("X-Note" to "a\r\n $marker")), route.ok + 400))
        }
    }

    /** Cookies: the apps read none but the api's own sign-in cookies, so anything Tomcat takes answers as if there were no cookie. */
    fun cookieCases(route: Route): List<Case> = buildList {
        for ((what, value) in listOf(
            "raw UTF-8" to "theme=\u00e2\u0082\u00ac$marker",
            "a C1 control" to "a=$marker\u0085",
            "Latin-1" to "a=\u00e9$marker",
            "quotes Tomcat can't read" to "session=$marker\"x\"",
            "a name only" to marker,
            "an old version attribute" to "\$Version=1; $marker=1; \$Path=/",
            "a session id" to "JSESSIONID=$marker",
            "many" to (1..200).joinToString("; ") { "c$it=$marker" },
            "an encoded value" to "a=%zz$marker%00",
        )) {
            add(Case("Cookie with $what", request(route, withHeader(route.headers, "Cookie", value)), route.ok))
        }
        add(Case("Cookie with a control", request(route, withHeader(route.headers, "Cookie", "a=$marker\u0007")), setOf(400)))
        add(Case("two Cookie headers", request(route, route.headers + ("Cookie" to "a=1") + ("Cookie" to "b=$marker\u00e9")), route.ok))
    }

    /** The route's path with odd segments, escapes and characters: refused, or not found. */
    fun pathCases(route: Route): List<Case> {
        val path = route.path.substringBefore('?')
        val query = route.path.substringAfter('?', "").let { if (it.isEmpty()) "" else "?$it" }
        val notThere = setOf(400, 404) + route.refusals["path"].orEmpty()
        val second = path.indexOf('/', 1).let { if (it < 0) path.length else it }
        return buildList {
            for ((what, target) in listOf(
                "a bad escape" to "$path/$marker%zz",
                "a cut-off escape" to "$path/$marker%",
                "an encoded slash" to "$path%2f$marker",
                "encoded dot segments" to "$path/%2e%2e/$marker",
                "dot segments" to "$path/../$marker",
                "a dot segment" to "$path/./$marker",
                "an overlong UTF-8 slash" to "$path/$marker%c0%af",
                "bytes that aren't UTF-8" to "$path/$marker%ff%fe",
                "encoded UTF-8" to "$path/$marker%e2%82%ac",
                "an encoded C1 control" to "$path/$marker%c2%85",
                "an encoded NUL" to "$path/$marker%00",
                "an encoded backslash" to "$path/$marker%5c",
                "a backslash" to "$path\\$marker",
                "a path parameter" to "$path;$marker=1",
                "a bad escape in a path parameter" to "$path;$marker=%zz$marker",
                "a bad escape in a path parameter with no name" to "$path;%zz$marker",
                "a cut-off escape in a path parameter" to "$path;a=%",
                "a bad escape in a path parameter mid-path" to path.substring(0, second) + ";g=%zz$marker" + path.substring(second),
                "a session id" to "$path;jsessionid=$marker",
                "a double slash" to "/$path/$marker",
                "an encoded percent" to "$path/$marker%25",
                "a raw C1 control" to "$path/$marker\u0085",
                "raw UTF-8" to "$path/$marker\u00e2\u0082\u00ac",
                "a raw control" to "$path/$marker\u0001",
                "a fragment" to "$path#$marker",
                "an extra segment" to "$path/$marker",
                "a trailing slash" to "$path/",
                "a marker and a trailing slash" to "$path/$marker/",
            )) {
                add(Case("path with $what", request(route, target = target + query), notThere))
            }
            for (phrase in GONE_AWAY) {
                val encoded = "$phrase $marker".replace(" ", "%20")
                for ((what, target) in listOf("" to "$path/$encoded", ", with a C1 control" to "$path/$encoded%C2%85")) {
                    add(Case("path says $phrase$what", request(route, target = target + query), notThere))
                }
            }
            add(Case("path too long", request(route, target = "$path/${marker.repeat(1 + 20_000 / marker.length)}"), setOf(TOO_LONG)))
            for ((what, target) in listOf("an absolute URL" to "http://$marker.example$path", "an absolute URL with a user" to "http://$marker@127.0.0.1$path")) {
                add(Case("path with $what", request(route, target = target + query), notThere + route.ok))
            }
        }
    }

    /** Query strings: parts with no '=', bad escapes, refused names, too many parts. */
    fun queryCases(route: Route): List<Case> {
        val path = route.path.substringBefore('?')
        val query = route.path.substringAfter('?', "")
        val join = if (query.isEmpty()) "?" else "?$query&"
        val allowed = route.ok + 400 + route.refusals["query"].orEmpty()
        return buildList {
            for ((what, part) in listOf(
                "a part with no '='" to marker,
                "a part with no name" to "=$marker",
                "a bad escape in a value" to "a=$marker%zz",
                "a bad escape in a name" to "$marker%zz=1",
                "a cut-off escape" to "a=$marker%",
                "an encoded control in a name" to "x%01$marker=1",
                "an encoded C1 control in a name" to "x%c2%85$marker=1",
                "an encoded C1 control in a value" to "x=$marker%c2%85",
                "bytes that aren't UTF-8" to "a=$marker%ff",
                "an overlong UTF-8" to "a=%c0%af$marker",
                "an encoded NUL" to "a=$marker%00",
                "a plus" to "a=$marker+x",
                "empty parts" to "&&$marker&&",
                "too many parts" to (0..1_100).joinToString("&") { "p$it" } + "&$marker",
                "repeated parts" to "a=1&a=$marker",
            )) {
                add(Case("query with $what", request(route, target = "$path$join$part"), allowed))
            }
            for ((what, part) in listOf("a raw control" to "a=$marker\u0001", "a raw space" to "a=$marker b")) {
                add(Case("query with $what", request(route, target = "$path$join$part"), setOf(400)))
            }
            add(Case("query with raw UTF-8", request(route, target = "$path${join}a=$marker\u00e2\u0082\u00ac"), allowed))
            for (name in query.split('&').map { it.substringBefore('=') }.filter { it.isNotEmpty() }.distinct()) {
                val others = query.split('&').filter { it.substringBefore('=') != name }
                for ((what, value) in listOf(
                    "empty" to "",
                    "an encoded NUL" to "$marker%00",
                    "an encoded C1 control" to "$marker%c2%85",
                    "bytes that aren't UTF-8" to "$marker%ff",
                    "a bad escape" to "$marker%zz",
                    "a lone surrogate" to "$marker%ed%a0%80",
                    "long" to marker.repeat(1 + 2_000 / marker.length),
                )) {
                    val target = path + "?" + (others + "$name=$value").joinToString("&")
                    add(Case("query $name $what", request(route, target = target), allowed))
                }
            }
        }
    }

    /** Other methods on the route's path, an unknown one, lower case, TRACE, CONNECT. */
    fun methodCases(route: Route): List<Case> {
        // 403: a state-changing method without the app's Origin (CSRF, CORS).
        val refused = setOf(400, 403, 404) + route.refusals["method"].orEmpty()
        return buildList {
            for (method in listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE").filter { it !in route.served }) {
                val body = if (method in BODY_METHODS) "{\"$marker\":1}" else null
                add(Case("$method instead", request(method, route.path, route.headers + bodyType(body), body), refused + route.ok))
            }
            add(Case("an unknown method", request(marker.uppercase(), route.path, route.headers, null), setOf(400)))
            add(Case("a lower-case method", request(route.method.lowercase(), route.path, route.headers, route.body), setOf(400)))
            add(Case("a method that isn't a token", request("G(T$marker", route.path, route.headers, null), setOf(400)))
            add(Case("TRACE", request("TRACE", route.path, route.headers, null), setOf(400, 404)))
            add(Case("CONNECT", request("CONNECT", "$marker.example:443", route.headers, null), setOf(400, 404)))
            add(Case("OPTIONS", request("OPTIONS", route.path, route.headers, null), setOf(200, 400, 401, 403, 404)))
        }
    }

    /** Headers and bodies past the limits, and lengths that don't add up. */
    fun sizeCases(route: Route): List<Case> = buildList {
        add(Case("a header over the limit", request(route, route.headers + ("X-Big" to marker.repeat(1 + 20_000 / marker.length))), setOf(400)))
        add(Case("too many headers", request(route, route.headers + (1..120).map { "X-$it" to marker }), setOf(400)))
        val join = if ('?' in route.path) "&" else "?"
        add(Case("a request line over the limit", request(route, target = route.path + join + "a=$marker&".repeat(1 + 20_000 / marker.length)), setOf(TOO_LONG)))
        val body = route.body ?: "{}"
        for ((what, headers) in listOf(
            "a Content-Length that isn't a number" to listOf("Content-Length" to marker),
            "two different Content-Lengths" to listOf("Content-Length" to "${body.length}", "Content-Length" to "${body.length + 1}"),
            "a negative Content-Length" to listOf("Content-Length" to "-1$marker"),
            "an unknown Transfer-Encoding" to listOf("Transfer-Encoding" to marker),
        )) {
            add(Case(what, request(route.method, route.path, route.headers + headers, body), setOf(400)))
        }
        val both = route.headers + ("Transfer-Encoding" to "chunked") + ("Content-Length" to "${body.length}")
        add(Case("Transfer-Encoding and Content-Length", request(route.method, route.path, both, body), setOf(400) + route.ok))
        val chunked = route.headers + ("Transfer-Encoding" to "chunked")
        add(Case("a bad chunk size", request(route.method, route.path, chunked, "zz$marker\r\n$body\r\n0\r\n\r\n"), setOf(400) + route.ok))
        add(Case("a chunk with an extension", request(route.method, route.path, chunked, "${Integer.toHexString(body.length)};$marker=1\r\n$body\r\n0\r\n\r\n"), setOf(400) + route.ok))
        add(Case("a chunk trailer", request(route.method, route.path, chunked, "${Integer.toHexString(body.length)}\r\n$body\r\n0\r\nX-$marker: $marker\r\n\r\n"), setOf(400) + route.ok))
        add(Case("Expect something unknown", request(route, route.headers + ("Expect" to "100-$marker")), setOf(400) + route.ok))
        add(Case("a body over 64 KiB", request(route, body = "{\"$marker\":\"${"x".repeat(70_000)}\"}"), route.ok + 400 + route.refusals["body"].orEmpty()))
        add(cutShort(route))
        add(cutAndReset(route))
    }

    /** The body stops halfway through its Content-Length and the client says it is done (a closed tab). */
    fun cutShort(route: Route): Case {
        val body = route.body?.ifEmpty { null } ?: "{\"$marker\":1}"
        val headers = withHeader(route.headers, "Content-Length", "${body.length}")
        return Case("a body cut short", request(route.method, route.path, headers, body.take(body.length / 2)), route.ok + 400 + route.refusals["body"].orEmpty())
    }

    /** The body stops halfway through its Content-Length and the connection is reset (a dropped network). */
    fun cutAndReset(route: Route): Case =
        cutShort(route).copy(name = "a body cut short by a reset", allowed = setOf(0), reset = true)

    /** Host: odd, refused, missing, doubled; Origin: elsewhere, not a URL, doubled. */
    fun hostCases(route: Route): List<Case> = buildList {
        val rest = route.headers.filter { !it.first.equals("Host", true) }
        for ((what, host) in listOf(
            "a name" to "$marker.example",
            "a name and a port" to "$marker.example:8080",
            "an IPv6 address" to "[::1]",
            "a port past the last one" to "$marker:99999",
        )) {
            add(Case("Host with $what", request(route, listOf("Host" to host) + rest), route.ok))
        }
        for ((what, host) in listOf(
            "a port that isn't a number" to "$marker:$marker",
            "an open bracket" to "[$marker",
            "a user" to "$marker@x",
            "a space" to "$marker x",
            "UTF-8" to "$marker\u00e2\u0082\u00ac",
            "a comma" to "$marker,x",
        )) {
            add(Case("Host with $what", request(route, listOf("Host" to host) + rest), setOf(400)))
        }
        add(Case("two Hosts", request(route, listOf("Host" to "x", "Host" to marker) + rest), setOf(400)))
        add(Case("no Host", request(route, rest), setOf(400)))
        val origin = route.ok + 400 + route.refusals["Origin"].orEmpty()
        for ((what, value) in listOf(
            "elsewhere" to "https://$marker.example",
            "not a URL" to marker,
            "null" to "null",
            "a path" to "https://$marker.example/x",
            // The request's own host with a port Spring can't read: past an int or {x}, it throws past its CORS check's catch.
            "here with a port that isn't a number" to "http://127.0.0.1:5$marker",
            "here with a port past an int" to "http://$marker@127.0.0.1:99999999999",
            "here with a port of 7,000 digits" to "http://127.0.0.1:${"9".repeat(7_000)}",
            "here with a port with leading zeros" to "http://127.0.0.1:0099999999999",
            "here in mixed case" to "HtTp://127.0.0.1:99999999999",
            "here with a trailing slash" to "http://127.0.0.1:99999999999/",
            "here with a template for a port" to "http://127.0.0.1:{$marker}",
        )) {
            add(Case("Origin $what", request(route, withHeader(route.headers, "Origin", value)), origin))
        }
        val ipv6 = withHeader(listOf("Host" to "[::1]") + rest, "Origin", "http://$marker@[::1]:99999999999")
        add(Case("Origin here by IPv6 with a port past an int", request(route, ipv6), origin))
        add(Case("two Origins", request(route, route.headers.filter { !it.first.equals("Origin", true) } + ("Origin" to "https://$marker.example") + ("Origin" to "https://x.example")), origin))
    }

    /** Ranges that aren't ranges, overflow, run backwards or ask for too many; an If-Range that matches nothing. */
    fun rangeCases(route: Route): List<Case> = buildList {
        if (route.method != "GET") return@buildList
        val allowed = route.ok + 400 + route.refusals["Range"].orEmpty()
        for ((what, value) in listOf(
            "not in bytes" to "$marker=0-1",
            "not numbers" to "bytes=$marker",
            "a number past the longest" to "bytes=99999999999999999999$marker-",
            "backwards" to "bytes=9-1,$marker",
            "too many" to (0..500).joinToString(",", "bytes=") { "$it-$it" } + ",$marker",
            "an empty suffix" to "bytes=-0$marker",
        )) {
            add(Case("Range $what", request(route, withHeader(route.headers, "Range", value)), allowed))
        }
        val ifRange = withHeader(withHeader(route.headers, "Range", "bytes=0-1"), "If-Range", "\"$marker\"")
        add(Case("If-Range that matches nothing", request(route, ifRange), allowed + route.refusals["If-Range"].orEmpty()))
    }

    /**
     * OPTIONS * asks about the server, not a path: Tomcat answers it itself, before any valve or filter, with a 200,
     * Allow and none of the headers every answer has. One Tomcat refuses is answered as any refused request is.
     */
    fun asteriskCases(): List<Case> = buildList {
        val note = "X-Note" to marker
        add(Case("OPTIONS *", request("OPTIONS", "*", listOf(HOST, note), null), setOf(200), bare = true))
        for ((what, headers) in listOf(
            "no Host" to listOf(note),
            "two Hosts" to listOf(HOST, "Host" to marker),
            "a Host with a space" to listOf("Host" to "$marker x"),
            "an unknown Transfer-Encoding" to listOf(HOST, "Transfer-Encoding" to marker),
            "a Content-Length that isn't a number" to listOf(HOST, "Content-Length" to marker),
            "a header with a control" to listOf(HOST, "X-Note" to "$marker\u0001"),
            "a header over the limit" to listOf(HOST, "X-Big" to marker.repeat(1 + 20_000 / marker.length)),
        )) {
            add(Case("OPTIONS * with $what", request("OPTIONS", "*", headers, null), setOf(400)))
        }
        val expect = listOf(HOST, "Expect" to "100-$marker")
        add(Case("OPTIONS * expecting something unknown", request("OPTIONS", "*", expect, null), setOf(400)))
        for (version in listOf("HTTP/9.9", "HTTP/1.$marker")) {
            add(Case("OPTIONS * over $version", request("OPTIONS", "*", listOf(HOST, note), null, version), setOf(400)))
        }
    }

    /** HTTP/0.9, unknown versions, the HTTP/2 preface, upgrades. */
    fun protocolCases(route: Route): List<Case> = buildList {
        add(Case("HTTP/0.9", "GET ${route.path}?$marker\r\n", setOf(0, 200, 400, 401, 404) + route.ok, bare = true))
        add(Case("HTTP/1.0", request(route.method, route.path, route.headers, route.body, "HTTP/1.0"), route.ok + 400))
        add(Case("an unknown version", request(route.method, route.path, route.headers, route.body, "HTTP/9.9"), setOf(400)))
        add(Case("a version that isn't one", request(route.method, route.path, route.headers, route.body, "HTTP/1.$marker"), setOf(400)))
        add(Case("the HTTP/2 preface", "PRI * HTTP/2.0\r\n\r\nSM$marker\r\n\r\n", setOf(400)))
        add(Case("an h2c upgrade", request(route, route.headers + ("Upgrade" to "h2c") + ("HTTP2-Settings" to marker)), route.ok + 400))
        add(Case("a WebSocket upgrade", request(route, route.headers + ("Upgrade" to "websocket") + ("Sec-WebSocket-Key" to marker) + ("Sec-WebSocket-Version" to "13")), route.ok + 400))
    }

    /**
     * Accept and Content-Type values that are valid media types holding the marker: Spring takes them in, not refuses
     * them. Both apps ignore Accept, so each Accept answers as if there were none. Two fill the request to just under
     * Tomcat's limit: an answer whose Content-Type repeated one would outgrow Tomcat's 8 KiB of answer headers.
     */
    fun mediaTypeCases(route: Route): List<Case> = buildList {
        for (value in listOf("application/x-$marker+json", "*/*;$marker=1", "text/$marker, */*", "application/json;q=0.9;$marker=1, */*;q=0.1")) {
            add(Case("Accept $value", request(route, withHeader(route.headers, "Accept", value)), route.ok))
        }
        // Each */* with its own q matches both JSON types an answer can take: 99 types, and Spring sorts at most 50.
        val spread = (1..49).joinToString(", ") { "*/*;q=0.${it.toString().padStart(3, '0')}" } + ", application/json;$marker=1"
        add(Case("Accept that matches more than 50 answer types", request(route, withHeader(route.headers, "Accept", spread)), route.ok))
        add(Case("Accept with one long parameter", filled(route, "Accept", "application/json;$marker="), route.ok))
        add(Case("Accept with a long subtype", filled(route, "Accept", "application/x-$marker", "+json"), route.ok))
        for (value in listOf("application/x-$marker+json", "application/json;$marker=1", "text/$marker")) {
            add(Case("Content-Type $value", request(route, withHeader(route.headers, "Content-Type", value)), typeRefused(route)))
        }
    }

    /** The route's request with header name set to prefix, filler and suffix, the head as long as Tomcat takes. */
    fun filled(route: Route, name: String, prefix: String, suffix: String = ""): String {
        val head = request(route, withHeader(route.headers, name, prefix + suffix)).length - route.body.orEmpty().length
        return request(route, withHeader(route.headers, name, prefix + "a".repeat(FULL_HEAD - head) + suffix))
    }

    /**
     * Preflights from origin to the route's path, each naming one of names (or all of them) over and over until the
     * request is just under Tomcat's limit, then a name with the marker: an answer that repeats them outgrows it.
     */
    fun preflightCases(route: Route, origin: String, names: List<String>, allowed: Set<Int>): List<Case> {
        val path = route.path.substringBefore('?')
        val method = if (route.method == "OPTIONS") "GET" else route.method
        val headers = listOf(HOST, "Origin" to origin, "Access-Control-Request-Method" to method)
        return (names + names.joinToString(",")).map { name ->
            val last = "x-$marker"
            val room = HEAD_ROOM - request("OPTIONS", path, headers + ("Access-Control-Request-Headers" to last), null).length
            val asked = "$name,".repeat(room / (name.length + 1)) + last
            Case("a preflight naming $name over and over", request("OPTIONS", path, headers + ("Access-Control-Request-Headers" to asked), null), allowed)
        }
    }

    /**
     * Caller text that says the client went away. Spring takes an error whose deepest message holds "broken pipe" or
     * "connection reset by peer" for a client that hung up, and logs it whole (DisconnectedClient): so this text goes
     * where errors' messages quote the caller. Header values (the firewall quotes one it refuses), the path, query and
     * form names and values, Host, Content-Type and Accept parameters, and JSON names and values (the path's are
     * pathCases').
     */
    fun goneAwayCases(route: Route): List<Case> = buildList {
        val names = (route.headers.map { it.first } + COMMON_HEADERS).filter { !it.equals("Host", true) }.distinctBy { it.lowercase() }
        val path = route.path.substringBefore('?')
        val query = route.path.substringAfter('?', "")
        val join = if (query.isEmpty()) "?" else "?$query&"
        val queryAllowed = route.ok + 400 + route.refusals["query"].orEmpty()
        for (phrase in GONE_AWAY) {
            val said = "$phrase $marker"
            val encoded = said.replace(" ", "%20")
            for (name in names) {
                val original = route.headers.firstOrNull { it.first.equals(name, true) }?.second.orEmpty()
                val allowed = route.ok + 400 + route.refusals[name].orEmpty()
                add(Case("$name says $phrase, with a C1 control", request(route, withHeader(route.headers, name, "$original $said\u0085")), allowed))
                add(Case("$name says $phrase", request(route, withHeader(route.headers, name, "$original $said")), allowed))
            }
            for (part in listOf("$encoded=1", "$encoded%C2%85=1", "a=$encoded", "a=$encoded%C2%85")) {
                add(Case("query $part", request(route, target = "$path$join$part"), queryAllowed))
            }
            for (name in query.split('&').map { it.substringBefore('=') }.filter { it.isNotEmpty() }.distinct()) {
                val others = query.split('&').filter { it.substringBefore('=') != name }
                for (value in listOf(encoded, "$encoded%C2%85")) {
                    add(Case("query $name=$value", request(route, target = path + "?" + (others + "$name=$value").joinToString("&")), queryAllowed))
                }
            }
            val rest = route.headers.filter { !it.first.equals("Host", true) }
            add(Case("Host says $phrase", request(route, listOf("Host" to said) + rest), setOf(400)))
            for (type in listOf("text/x;a=\"$said\"", "application/json;charset=\"$said\"", said)) {
                add(Case("Content-Type $type", request(route, withHeader(route.headers, "Content-Type", type)), typeRefused(route)))
            }
            for (accept in listOf("text/x;a=\"$said\"", "*/*;q=\"$said\"", said)) {
                add(Case("Accept $accept", request(route, withHeader(route.headers, "Accept", accept)), route.ok))
            }
            if (route.json) {
                add(Case("JSON name says $phrase", request(route, body = "{\"$said\":1}"), setOf(400, 413)))
                for (body in eachValueAs(route.body.orEmpty(), said)) {
                    add(Case("JSON $body", request(route, body = body), route.ok + 400))
                }
                val form = withHeader(route.headers, "Content-Type", "application/x-www-form-urlencoded")
                for (part in listOf("$encoded=1", "$encoded%C2%85=1", "a=$encoded%C2%85")) {
                    add(Case("form $part", request(route, form, part), setOf(400, 413) + route.refusals["Content-Type"].orEmpty()))
                }
            }
        }
    }

    /** body with each value in it, one at a time, set to the string text (and each object or array in it, whole). */
    private fun eachValueAs(body: String, text: String): List<String> {
        val root = runCatching { JSON.readTree(body) }.getOrNull() ?: return emptyList()
        val value = JSON.nodeFactory.stringNode(text)
        fun variants(node: JsonNode): List<JsonNode> = when (node) {
            is ObjectNode -> node.properties().flatMap { (name, child) ->
                (variants(child) + value).map { replaced -> node.deepCopy().also { it.set(name, replaced) } }
            }
            is ArrayNode -> (0 until node.size()).flatMap { index ->
                (variants(node[index]) + value).map { replaced -> node.deepCopy().also { it.set(index, replaced) } }
            }
            else -> emptyList()
        }
        return variants(root).map(JSON::writeValueAsString)
    }

    /** Bodies that aren't the JSON the route takes, each with the marker in it. */
    fun jsonCases(route: Route): List<Case> = buildList {
        for ((what, body) in listOf(
            "cut off" to "{\"name\":\"$marker",
            "an unknown field" to "{\"$marker\":1}",
            "a bare word" to "{\"name\":$marker}",
            "a duplicate key" to "{\"name\":\"a\",\"name\":\"$marker\"}",
            "a wrong type" to "{\"name\":[\"$marker\"]}",
            "a number for text" to "{\"name\":1$marker}",
            "a huge number" to "{\"name\":1e999999,\"x\":\"$marker\"}",
            "deep nesting" to "[".repeat(2_000) + marker,
            "bytes that aren't UTF-8" to "{\"name\":\"\u00ff\u00fe$marker\"}",
            "a raw NUL" to "{\"name\":\"a\u0000$marker\"}",
            "an escaped NUL" to "{\"name\":\"a\\u0000$marker\"}",
            "trailing data" to "{}$marker",
            "an array" to "[\"$marker\"]",
            "a string" to "\"$marker\"",
            "null" to "null",
            "empty" to "",
            "over the limit" to "{\"name\":\"${marker.repeat(1 + 70_000 / marker.length)}\"}",
            "comments" to "/* $marker */ {}",
            "single quotes" to "{'name':'$marker'}",
        )) {
            add(Case("JSON $what", request(route, body = body), setOf(400, 413)))
        }
        add(Case("JSON after a byte order mark", request(route, body = "\u00ef\u00bb\u00bf" + route.body), route.ok + 400))
        // Jackson reads a lone surrogate escape; the contract's text rules don't refuse one.
        add(Case("JSON with a lone surrogate", request(route, body = route.body?.replace(marker, "\\ud800$marker")), route.ok + 400))
        for ((what, type) in listOf(
            "an unknown charset" to "application/json; charset=$marker",
            "UTF-16" to "application/json; charset=UTF-16",
            "a type that isn't one" to marker,
            "another type" to "text/$marker",
            "a bad parameter" to "application/json; $marker",
            "XML" to "application/xml",
            "multipart" to "multipart/form-data; boundary=$marker",
        )) {
            add(Case("Content-Type $what", request(route, withHeader(route.headers, "Content-Type", type)), typeRefused(route)))
        }
        add(Case("Content-Encoding gzip", request(route, route.headers + ("Content-Encoding" to "gzip")), setOf(400) + route.ok))
        add(Case("Content-Encoding unknown", request(route, route.headers + ("Content-Encoding" to marker)), setOf(400) + route.ok))
    }

    /** Form bodies, which Spring turns into parameters on a POST: bad escapes, no '=', refused names, too many. */
    fun formCases(route: Route): List<Case> = buildList {
        val form = withHeader(route.headers, "Content-Type", "application/x-www-form-urlencoded")
        for ((what, body) in listOf(
            "a part with no '='" to marker,
            "a part with no name" to "=$marker",
            "a bad escape in a value" to "grant=$marker%zz",
            "a bad escape in a name" to "$marker%zz=1",
            "an encoded C1 control in a name" to "$marker%C2%85=1",
            "an encoded control in a name" to "$marker%01=1",
            "bytes that aren't UTF-8" to "a=$marker%ff",
            "a plain form" to "name=$marker",
            "too many parts" to (0..1_100).joinToString("&") { "p$it=$marker" },
            "over the form limit" to "a=" + marker.repeat(1 + 70_000 / marker.length),
        )) {
            add(Case("form $what", request(route, form, body), setOf(400, 413) + route.refusals["Content-Type"].orEmpty()))
        }
        val charset = withHeader(route.headers, "Content-Type", "application/x-www-form-urlencoded; charset=$marker")
        add(Case("form with an unknown charset", request(route, charset, "a=$marker"), setOf(400) + route.refusals["Content-Type"].orEmpty()))
        val chunked = form + ("Transfer-Encoding" to "chunked")
        val body = "a=$marker%zz"
        add(Case("a chunked form", request(route, chunked, "${Integer.toHexString(body.length)}\r\n$body\r\n0\r\n\r\n"), setOf(400) + route.refusals["Content-Type"].orEmpty()))
    }

    /** Paths nothing serves, with and without a trailing slash, by every method. */
    fun unknownPaths(paths: List<String>, headers: List<Pair<String, String>>, allowed: Set<Int>): List<Case> = buildList {
        for (path in paths.flatMap { listOf(it, "$it/") }) {
            for (method in listOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
                val body = if (method in BODY_METHODS) "{\"$marker\":1}" else null
                val options = if (method == "OPTIONS") setOf(200) else emptySet()
                add(Case("$method $path", request(method, path, headers + bodyType(body), body), allowed + options))
            }
        }
    }

    /**
     * Sends each case and returns what went wrong: a status it may not answer, any 5xx, an answer header that repeats
     * the marker, an error that isn't an ApiError, or one without every answer's headers (lower-case names). signed:
     * the answer headers that may hold the marker because a grant the api signed carries it, not the caller.
     */
    fun check(port: Int, cases: List<Case>, everyAnswer: Map<String, String>, signed: Set<String> = emptySet()): List<String> = cases.mapNotNull { case ->
        val answer = try {
            send(port, case)
        } catch (error: IOException) {
            return@mapNotNull "${case.name}: no answer (${error.javaClass.simpleName})"
        }
        val head = case.request.startsWith("HEAD ")
        val echoed = answer.headers.filter { (name, value) -> name !in signed && value.contains(marker, ignoreCase = true) }.keys
        when {
            answer.status !in case.allowed -> "${case.name}: ${answer.status}, not one of ${case.allowed.sorted()}: ${answer.body.take(200)}"
            answer.status >= 500 -> "${case.name}: ${answer.status}"
            case.bare && answer.status != 0 && everyAnswer.keys.any { it in answer.headers } ->
                "${case.name}: ${answer.status} with answer headers, so Tomcat no longer answers it itself: ${answer.headers}"
            case.bare || answer.status == 0 -> null
            echoed.isNotEmpty() -> "${case.name}: ${answer.status} repeats what was sent in $echoed"
            everyAnswer != answer.headers.filterKeys { it in everyAnswer } -> "${case.name}: ${answer.status} without every answer's headers: ${answer.headers}"
            answer.status >= 400 && !head && !answer.body.startsWith("{\"error\":{\"code\":\"") -> "${case.name}: ${answer.status} with ${answer.body.take(200)}"
            else -> null
        }
    }

    /**
     * What spec doesn't document of what the corpus lets each route answer as itself: every status its cases on its
     * own path and method allow, but everyRoute's, which spec's info text gives every route (414 in both), and those
     * of the cases Tomcat answers itself or that get no answer. A route that isn't one of spec's operations is left out.
     */
    fun undocumented(spec: OpenApiSpec, routes: List<Route>, everyRoute: Set<Int> = setOf(TOO_LONG)): List<String> = routes.mapNotNull { route ->
        val operation = spec.find(route.method, route.path.substringBefore('?')) ?: return@mapNotNull null
        val statuses = ownCases(route).filter { !it.bare && !it.reset }.flatMap { it.allowed }.toSet() - everyRoute - 0
        val missing = statuses.filter { !operation.node.path("responses").has("$it") }.sorted()
        if (missing.isEmpty()) null else "$operation does not document ${missing.joinToString()}"
    }

    /**
     * Like RawRequests.send, but an answer that comes before the whole request is written still counts. 0: none. A
     * reset case waits for the server to read what was sent, then resets the connection.
     */
    private fun send(port: Int, case: Case): RawRequests.Answer {
        Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
            socket.soTimeout = 20_000
            if (case.reset) {
                socket.getOutputStream().write(case.request.toByteArray(Charsets.ISO_8859_1))
                socket.getOutputStream().flush()
                Thread.sleep(RESET_AFTER_MS)
                socket.setSoLinger(true, 0)
                return RawRequests.Answer(0, emptyMap(), "")
            }
            val writer = Thread.ofVirtual().start {
                try {
                    socket.getOutputStream().write(case.request.toByteArray(Charsets.ISO_8859_1))
                    socket.shutdownOutput()
                } catch (_: IOException) {
                }
            }
            val bytes = try {
                socket.getInputStream().readAllBytes()
            } catch (error: SocketException) {
                if (error.message?.contains("reset", ignoreCase = true) != true) throw error
                ByteArray(0)
            }
            writer.join(20_000)
            val text = bytes.toString(Charsets.ISO_8859_1)
            val lines = text.substringBefore("\r\n\r\n").split("\r\n")
            val status = lines.first().takeIf { it.startsWith("HTTP/") }?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            return RawRequests.Answer(status, RawRequests.headersOf(lines.drop(1)), if (status == 0) text else text.substringAfter("\r\n\r\n", ""))
        }
    }

    /** What a Content-Type the route doesn't take answers: what it answers as sent, 400, or its own refusal. */
    private fun typeRefused(route: Route) = route.ok + 400 + route.refusals["Content-Type"].orEmpty()

    private fun bodyHeaders(route: Route) = if (route.body != null) "Content-Length: ${route.body.length}\r\n" else ""

    private fun bodyType(body: String?) = if (body != null) listOf("Content-Type" to "application/json") else emptyList()

    companion object {
        val HOST = "Host" to "127.0.0.1"

        /** What Tomcat answers for a request line over its limit (docs/architecture.md, Security bar). */
        const val TOO_LONG = 414

        /** A request head this long fits Tomcat's 8 KiB header limit. */
        private const val HEAD_ROOM = 8_000

        /** A request head this long, request line included, is just under Tomcat's limit of 8,192 bytes. */
        private const val FULL_HEAD = 8_160

        /** What Spring looks for in an error's deepest message to tell a client went away (DisconnectedClientHelper). */
        val GONE_AWAY = listOf("broken pipe", "connection reset by peer")

        private const val RESET_AFTER_MS = 200L

        private val JSON: JsonMapper = JsonMapper.builder().build()

        /** Headers browsers, proxies and clients send, besides a route's own. */
        val COMMON_HEADERS = listOf(
            "Accept", "Accept-Language", "Accept-Encoding", "User-Agent", "Referer", "Cookie", "Origin", "Authorization",
            "Content-Type", "Range", "If-Range", "If-None-Match", "If-Modified-Since", "X-Forwarded-For",
            "X-Forwarded-Proto", "X-Forwarded-Host", "Forwarded", "X-Requested-With", "Upload-Offset",
            "Access-Control-Request-Method", "Access-Control-Request-Headers", "Sec-Fetch-Site", "X-Note",
        )

        /** Characters Tomcat refuses in a header value: a 400 before the app. */
        val TOMCAT_REFUSES = mapOf(
            "NUL" to "\u0000",
            "a C0 control" to "\u0001",
            "ESC" to "\u001b",
            "DEL" to "\u007f",
            "a bare CR" to "\rx",
        )

        /** Characters Tomcat takes in a header value (as ISO-8859-1): Spring Security's firewall refuses the C1 ones. */
        val TOMCAT_TAKES = mapOf(
            "NEL, a C1 control" to "\u0085",
            "CSI, a C1 control" to "\u009b",
            "raw UTF-8" to "\u00e2\u0082\u00ac",
            "Latin-1" to "\u00e9",
            "a tab" to "\tx",
            "quotes" to "\"x\"",
            "an escape" to "%zz%00",
        )

        private val BODY_METHODS = setOf("POST", "PUT", "PATCH")

        /**
         * The log entries that hold any of secrets (ignoring case), stack traces included: per logger and level, how
         * many and the first line that holds one.
         */
        fun leaks(output: String, secrets: Collection<String>): List<String> {
            val found = linkedMapOf<String, Pair<Int, String>>()
            var logger = "(no entry)"
            for (line in output.lineSequence()) {
                LOG_ENTRY.find(line)?.let { logger = "${it.groupValues[1]} ${it.groupValues[2].trim()}" }
                if (secrets.any { line.contains(it, ignoreCase = true) }) {
                    val (count, first) = found[logger] ?: (0 to line.take(300))
                    found[logger] = count + 1 to first
                }
            }
            return found.map { (logger, seen) -> "$logger (${seen.first}): ${seen.second}" }
        }

        /** The log entries at WARN or ERROR, but for those of the loggers named in except (as the log writes them). */
        fun warnings(output: String, except: Set<String> = emptySet()): List<String> =
            output.lineSequence().mapNotNull { line -> LOG_ENTRY.find(line)?.let { line to it } }
                .filter { (_, entry) -> entry.groupValues[1] in setOf("WARN", "ERROR") && entry.groupValues[2] !in except }
                .map { (line, _) -> line.take(300) }.distinct().take(40).toList()

        /** Spring Boot's console format: time, level, pid, ---, [app], [thread], logger, ':'. */
        private val LOG_ENTRY = Regex("^\\d{4}-\\d{2}-\\d{2}T\\S+\\s+(\\w+) .*?\\] (\\S+)\\s+: ")

        /** headers with name set to value: replaced where it is, added at the end where it isn't. */
        fun withHeader(headers: List<Pair<String, String>>, name: String, value: String): List<Pair<String, String>> =
            if (headers.any { it.first.equals(name, true) }) {
                headers.map { if (it.first.equals(name, true)) it.first to value else it }
            } else {
                headers + (name to value)
            }
    }
}
