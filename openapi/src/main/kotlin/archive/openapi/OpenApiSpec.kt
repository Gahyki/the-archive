package archive.openapi

import com.networknt.schema.SchemaLocation
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SchemaRegistryConfig
import com.networknt.schema.dialect.Dialects
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.dataformat.yaml.YAMLMapper
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** One operation of a spec: its method, path template and where it sits in the document. */
class Operation internal constructor(
    val id: String,
    val method: String,
    val pathTemplate: String,
    internal val node: JsonNode,
    internal val pointer: String,
    internal val pathItem: JsonNode,
    internal val pathItemPointer: String,
) {
    private val segments = pathTemplate.split('/')

    /** An api operation's x-auth ("none" or "account"); null on the store's. */
    val auth: String? get() = node.path("x-auth").stringValue(null)

    /** Whether a request must carry a body. */
    val needsBody: Boolean get() = node.path("requestBody").path("required").asBoolean(false)

    /** The decoded path parameters when the raw path fits this template; null otherwise. */
    fun match(rawPath: String): Map<String, String>? {
        val parts = rawPath.split('/')
        if (parts.size != segments.size) {
            return null
        }
        val params = linkedMapOf<String, String>()
        for ((template, part) in segments.zip(parts)) {
            if (template.startsWith("{") && template.endsWith("}")) {
                if (part.isEmpty()) {
                    return null
                }
                params[template.substring(1, template.length - 1)] = decodeSegment(part)
            } else if (template != part) {
                return null
            }
        }
        return params
    }

    val parameterCount: Int get() = segments.count { it.startsWith("{") }

    override fun toString(): String = "$id ($method $pathTemplate)"
}

/**
 * A committed OpenAPI 3.1 spec (openapi/api.yaml or openapi/store.yaml) and
 * the checks HTTP tests run against it. Every check returns a list of
 * problems; an empty list means the request or response fits the spec.
 */
class OpenApiSpec private constructor(val name: String, yaml: String) {
    private val document: JsonNode = YAMLMapper.builder().build().readTree(yaml)
    private val baseIri = "https://archive.invalid/openapi/$name"
    private val registry: SchemaRegistry
    private val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

    val operations: List<Operation>

    init {
        val documentJson = JsonMapper.builder().build().writeValueAsString(document)
        val config = SchemaRegistryConfig.builder().formatAssertionsEnabled(true).build()
        registry = SchemaRegistry.withDefaultDialect(Dialects.getOpenApi31()) { builder ->
            builder.schemaRegistryConfig(config)
            builder.schemas(mapOf(baseIri to documentJson))
        }
        operations = buildList {
            for ((path, pathItem) in document.required("paths").properties()) {
                for (method in METHODS) {
                    val node = pathItem.get(method) ?: continue
                    val id = node.path("operationId").stringValue(null)
                        ?: error("$name: $method $path has no operationId")
                    val itemPointer = "/paths/${escape(path)}"
                    add(Operation(id, method.uppercase(), path, node, "$itemPointer/$method", pathItem, itemPointer))
                }
            }
        }
    }

    fun operation(id: String): Operation =
        operations.firstOrNull { it.id == id } ?: throw IllegalArgumentException("$name has no operation $id")

    /** The operation for a method and raw (still encoded) path; the template with the fewest parameters wins. */
    fun find(method: String, rawPath: String): Operation? =
        operations
            .filter { it.method == method.uppercase() && it.match(rawPath) != null }
            .minByOrNull { it.parameterCount }

    /** Problems with a JSON text against a named component schema, such as "BlobInfo". */
    fun checkSchema(schemaName: String, jsonText: String): List<String> {
        require(document.path("components").path("schemas").has(schemaName)) { "$name has no schema $schemaName" }
        val node = parseJson(jsonText) ?: return listOf("not JSON: $jsonText")
        return validate("/components/schemas/$schemaName", node)
    }

    fun schemaEnum(schemaName: String): List<String> =
        document.path("components").path("schemas").path(schemaName).path("enum").values().map { it.asString() }

    fun schemaNode(schemaName: String): JsonNode = document.path("components").path("schemas").path(schemaName)

    /** A node with its local \$ref followed. */
    fun resolveNode(node: JsonNode): JsonNode = resolve(node, "").first

    fun checkRequest(request: SpecRequest): List<String> {
        val operation = find(request.method, request.path) ?: return listOf("${request.method} ${request.path} is not in $name")
        val problems = mutableListOf<String>()
        val pathParams = operation.match(request.path).orEmpty()
        val parameters = parameters(operation)
        for (parameter in parameters) {
            val value: String? = when (parameter.location) {
                "path" -> pathParams[parameter.name]
                "query" -> request.query[parameter.name]?.let { values ->
                    if (values.size > 1) {
                        problems += "query ${parameter.name} given ${values.size} times"
                    }
                    values.first()
                }
                "header" -> headerValue(request, parameter.name)
                else -> null
            }
            if (value == null) {
                if (parameter.required) {
                    problems += "${parameter.location} ${parameter.name} is required"
                }
                continue
            }
            problems += checkValue("${parameter.location} ${parameter.name}", parameter.schemaPointer, value)
        }
        val known = parameters.filter { it.location == "query" }.map { it.name }.toSet()
        for (key in request.query.keys - known) {
            problems += "query $key is not in the spec"
        }
        problems += checkRequestBody(operation, request)
        return problems
    }

    fun checkResponse(request: SpecRequest, response: SpecResponse): List<String> {
        val operation = find(request.method, request.path) ?: return listOf("${request.method} ${request.path} is not in $name")
        val responses = operation.node.path("responses")
        val code = response.status.toString()
        val declared = responses.get(code) ?: return listOf("$operation does not document status $code")
        val (answer, answerPointer) = resolve(declared, "${operation.pointer}/responses/$code")
        val problems = mutableListOf<String>()
        for ((headerName, rawHeader) in answer.path("headers").properties()) {
            val (header, headerPointer) = resolve(rawHeader, "$answerPointer/headers/${escape(headerName)}")
            val value = response.header(headerName)
            if (value == null) {
                if (header.path("required").asBoolean(false)) {
                    problems += "header $headerName is missing"
                }
                continue
            }
            problems += checkValue("header $headerName", "$headerPointer/schema", value)
        }
        val content = answer.get("content")
        val bodyAllowed = content != null && request.method != "HEAD"
        if (!bodyAllowed) {
            if (response.body.isNotEmpty()) {
                problems += "status $code documents no body, but one came (${response.body.size} bytes)"
            }
            return problems
        }
        val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        val jsonSchema = content.get("application/json")
        if (jsonSchema != null) {
            if (contentType != "application/json") {
                problems += "status $code should be application/json, came as $contentType"
                return problems
            }
            val node = parseJson(response.text) ?: return problems + "status $code body is not JSON"
            problems += validate("$answerPointer/content/application~1json/schema", node)
        } else if (contentType == null) {
            problems += "status $code has no Content-Type"
        }
        return problems
    }

    private fun checkRequestBody(operation: Operation, request: SpecRequest): List<String> {
        val declared = operation.node.get("requestBody")
        if (declared == null) {
            return if (request.body != null && request.body.isNotEmpty()) {
                listOf("$operation takes no body")
            } else {
                emptyList()
            }
        }
        val (body, bodyPointer) = resolve(declared, "${operation.pointer}/requestBody")
        if (request.body == null) {
            return if (body.path("required").asBoolean(false)) listOf("$operation needs a body") else emptyList()
        }
        val contentType = request.contentType?.substringBefore(';')?.trim()?.lowercase()
            ?: return listOf("the body has no Content-Type")
        val media = body.path("content")
        if (!media.has(contentType)) {
            return listOf("$operation does not take $contentType")
        }
        if (contentType != "application/json") {
            return emptyList()
        }
        val node = parseJson(String(request.body, StandardCharsets.UTF_8)) ?: return listOf("the body is not JSON")
        return validate("$bodyPointer/content/application~1json/schema", node)
    }

    private fun headerValue(request: SpecRequest, name: String): String? {
        if (name.equals("Content-Length", ignoreCase = true)) {
            return request.body?.size?.toString()
        }
        return request.headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    }

    private class Parameter(val name: String, val location: String, val required: Boolean, val schemaPointer: String)

    private fun parameters(operation: Operation): List<Parameter> {
        val found = linkedMapOf<Pair<String, String>, Parameter>()
        fun collect(list: JsonNode, pointer: String) {
            list.values().forEachIndexed { index, raw ->
                val (parameter, parameterPointer) = resolve(raw, "$pointer/$index")
                val name = parameter.required("name").asString()
                val location = parameter.required("in").asString()
                found[location to name] = Parameter(
                    name,
                    location,
                    parameter.path("required").asBoolean(false),
                    "$parameterPointer/schema",
                )
            }
        }
        collect(operation.pathItem.path("parameters"), "${operation.pathItemPointer}/parameters")
        collect(operation.node.path("parameters"), "${operation.pointer}/parameters")
        return found.values.toList()
    }

    // Query, path and header values are text; the schema says what JSON value they stand for.
    private fun checkValue(what: String, schemaPointer: String, value: String): List<String> {
        val type = schemaType(schemaPointer)
        val node: JsonNode = when (type) {
            "integer" -> value.toLongOrNull()?.let { JsonNodeFactory.instance.numberNode(it) }
                ?: return listOf("$what is not an integer: $value")
            "number" -> value.toDoubleOrNull()?.let { JsonNodeFactory.instance.numberNode(it) }
                ?: return listOf("$what is not a number: $value")
            "boolean" -> when (value) {
                "true" -> JsonNodeFactory.instance.booleanNode(true)
                "false" -> JsonNodeFactory.instance.booleanNode(false)
                else -> return listOf("$what is not a boolean: $value")
            }
            else -> JsonNodeFactory.instance.stringNode(value)
        }
        return validate(schemaPointer, node).map { "$what: $it" }
    }

    private fun schemaType(pointer: String): String? {
        var (node, nodePointer) = resolve(document.at(pointer), pointer)
        repeat(8) {
            node.get("type")?.let { return it.asString() }
            val first = node.path("allOf").path(0)
            if (first.isMissingNode) {
                return null
            }
            val next = resolve(first, "$nodePointer/allOf/0")
            node = next.first
            nodePointer = next.second
        }
        return null
    }

    private fun validate(pointer: String, node: JsonNode): List<String> {
        val schema = registry.getSchema(SchemaLocation.of("$baseIri#$pointer"))
        return schema.validate(node).map { it.toString() }
    }

    private fun resolve(node: JsonNode, pointer: String): Pair<JsonNode, String> {
        var current = node
        var currentPointer = pointer
        repeat(8) {
            val ref = current.get("\$ref")?.asString() ?: return current to currentPointer
            require(ref.startsWith("#/")) { "$name: only local \$refs are supported, not $ref" }
            currentPointer = ref.substring(1)
            current = document.at(currentPointer)
            require(!current.isMissingNode) { "$name: \$ref $ref points nowhere" }
        }
        error("$name: \$ref chain too long at $pointer")
    }

    private fun parseJson(text: String): JsonNode? =
        try {
            json.readTree(text)
        } catch (_: Exception) {
            null
        }

    companion object {
        private val METHODS = listOf("get", "head", "post", "put", "patch", "delete")

        fun load(fileName: String): OpenApiSpec {
            val resource = OpenApiSpec::class.java.getResource("/openapi/$fileName")
                ?: throw IllegalArgumentException("no openapi/$fileName on the classpath")
            return OpenApiSpec(fileName, resource.readText())
        }

        val api: OpenApiSpec by lazy { load("api.yaml") }
        val store: OpenApiSpec by lazy { load("store.yaml") }

        internal fun escape(segment: String): String = segment.replace("~", "~0").replace("/", "~1")
    }
}

internal fun decodeSegment(segment: String): String =
    URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8)
