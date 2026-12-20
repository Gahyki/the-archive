package archive.openapi

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/** A request as the spec sees it. path is the raw path, still percent-encoded, without the query. */
class SpecRequest(
    val method: String,
    val path: String,
    val query: Map<String, List<String>> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
    val contentType: String? = null,
    val body: ByteArray? = null,
)

class SpecResponse(val status: Int, val headers: Map<String, List<String>>, val body: ByteArray) {
    val text: String get() = String(body, StandardCharsets.UTF_8)

    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

    fun headerValues(name: String): List<String> =
        headers.entries.filter { it.key.equals(name, ignoreCase = true) }.flatMap { it.value }

    fun json(): JsonNode = MAPPER.readTree(text)

    /** The error code of an ApiError body. */
    fun errorCode(): String = json().path("error").path("code").asString()

    override fun toString(): String = "HTTP $status $headers ${text.take(500)}"

    private companion object {
        val MAPPER: JsonMapper = JsonMapper.builder().build()
    }
}

/** How a request is held to the spec. VALID: it must fit. INVALID: it must not (a test of a refusal). */
enum class RequestCheck { VALID, INVALID }

/**
 * An HTTP client for tests that holds every exchange to a spec: the request
 * must fit (or, with RequestCheck.INVALID, must not), and the answer must be
 * a documented status with a body and headers that fit. Use raw() only for
 * requests that are outside the spec on purpose (unknown paths, broken
 * framing); its answers are not checked.
 */
class SpecClient(
    val spec: OpenApiSpec,
    val baseUri: URI,
    private val defaultHeaders: Map<String, String> = emptyMap(),
) {
    private val http: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    fun get(path: String, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("GET", path, headers = headers, check = check)

    fun head(path: String, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("HEAD", path, headers = headers, check = check)

    fun delete(path: String, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("DELETE", path, headers = headers, check = check)

    fun post(path: String, json: String? = null, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("POST", path, json?.toByteArray(), json?.let { JSON }, headers, check)

    fun put(path: String, json: String, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("PUT", path, json.toByteArray(), JSON, headers, check)

    fun patch(path: String, json: String, headers: Map<String, String> = emptyMap(), check: RequestCheck = RequestCheck.VALID) =
        send("PATCH", path, json.toByteArray(), JSON, headers, check)

    /** path may carry a query string ("/api/people?q=an"). */
    fun send(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
        check: RequestCheck = RequestCheck.VALID,
    ): SpecResponse {
        val allHeaders = defaultHeaders + headers
        val request = SpecRequest(method, path.substringBefore('?'), parseQuery(path), allHeaders, contentType, body)
        val requestProblems = spec.checkRequest(request)
        when (check) {
            RequestCheck.VALID -> if (requestProblems.isNotEmpty()) {
                throw AssertionError("$method $path does not fit ${spec.name}:\n  ${requestProblems.joinToString("\n  ")}")
            }
            RequestCheck.INVALID -> if (requestProblems.isEmpty()) {
                throw AssertionError("$method $path fits ${spec.name}, but the test says it shouldn't")
            }
        }
        if (spec.find(method, request.path) == null) {
            throw AssertionError("$method ${request.path} is not in ${spec.name}; use raw() for requests outside the spec")
        }
        val response = raw(method, path, body, contentType, allHeaders)
        val responseProblems = spec.checkResponse(request, response)
        if (responseProblems.isNotEmpty()) {
            throw AssertionError(
                "$method $path answered outside ${spec.name}:\n  ${responseProblems.joinToString("\n  ")}\n  $response",
            )
        }
        return response
    }

    /** Sends exactly this, with no spec checks. */
    fun raw(
        method: String,
        path: String,
        body: ByteArray? = null,
        contentType: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): SpecResponse {
        val builder = HttpRequest.newBuilder(baseUri.resolve(path)).timeout(Duration.ofSeconds(30))
        for ((name, value) in defaultHeaders + headers) {
            builder.header(name, value)
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType)
        }
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofByteArray(body)
        builder.method(method, publisher)
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
        return SpecResponse(response.statusCode(), response.headers().map(), response.body())
    }

    private fun parseQuery(path: String): Map<String, List<String>> {
        val query = path.substringAfter('?', "")
        if (query.isEmpty()) {
            return emptyMap()
        }
        return query.split('&').filter { it.isNotEmpty() }.groupBy(
            { decodeSegment(it.substringBefore('=').replace("+", " ")) },
            { decodeSegment(it.substringAfter('=', "").replace("+", " ")) },
        )
    }

    private companion object {
        const val JSON = "application/json"
    }
}
