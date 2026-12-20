package archive.openapi

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpecCheckTest {
    private val api = OpenApiSpec.api
    private val store = OpenApiSpec.store
    private val root = "00000000-0000-4000-8000-000000000001"
    private val blobId = "0123456789abcdef0123456789abcdef"

    private fun valid(schema: String, json: String, spec: OpenApiSpec = api) =
        assertEquals(emptyList(), spec.checkSchema(schema, json), "$schema should accept $json")

    private fun invalid(schema: String, json: String, spec: OpenApiSpec = api) =
        assertTrue(spec.checkSchema(schema, json).isNotEmpty(), "$schema should refuse $json")

    private fun json(response: String, status: Int = 200, headers: Map<String, List<String>> = emptyMap()) =
        SpecResponse(status, mapOf("Content-Type" to listOf("application/json")) + headers, response.toByteArray())

    @Test
    fun `paths match their templates and the literal route wins`() {
        assertEquals("listFolders", api.find("GET", "/api/folders")?.id)
        assertEquals("listAssets", api.find("GET", "/api/folders/$root/assets")?.id)
        assertEquals("blobRendition", store.find("GET", "/blobs/$blobId/original")?.id)
        assertEquals("blobInfo", store.find("GET", "/blobs/$blobId")?.id)
        assertNull(api.find("GET", "/api/nothing"))
        assertNull(api.find("PUT", "/api/folders"))
        assertEquals(mapOf("assetId" to "a/b"), api.operation("getAsset").match("/api/assets/a%2Fb"))
    }

    @Test
    fun `partial dates - a year, a year and month, or a real full date`() {
        valid("PartialDate", """{"year":2010}""")
        valid("PartialDate", """{"year":2010,"month":6}""")
        valid("PartialDate", """{"year":2010,"month":6,"day":15}""")
        for (bad in listOf(
            """{"year":2010,"day":15}""",
            """{"year":2010,"month":13}""",
            """{"year":2010,"month":0}""",
            """{"year":999}""",
            """{"year":10000}""",
            """{"year":2010.5}""",
            """{"year":"2010"}""",
            """{"year":2010,"month":6,"day":15,"hour":3}""",
            """{"month":6}""",
            "null",
        )) {
            invalid("PartialDate", bad)
        }
    }

    @Test
    fun `display names - no separators, no control characters, not dot names, at most 255`() {
        valid("DisplayName", "\"Trip 2010\"")
        for (bad in listOf("\"\"", "\"a/b\"", "\"a\\\\b\"", "\"..\"", "\".\"", "\"a\\u0007b\"", "\"${"x".repeat(256)}\"")) {
            invalid("DisplayName", bad)
        }
    }

    @Test
    fun `folder requests - unknown fields refused, an update needs something to change`() {
        valid("CreateFolderRequest", """{"parentId":"$root","name":"Trips"}""")
        valid("CreateFolderRequest", """{"parentId":"$root","name":"Mine","visibility":"private"}""")
        valid("CreateFolderRequest", """{"parentId":"$root","name":"Ours","visibility":"shared"}""")
        invalid("CreateFolderRequest", """{"parentId":"$root","name":"Trips","ownerSub":"x"}""")
        invalid("CreateFolderRequest", """{"parentId":"not-a-uuid","name":"Trips"}""")
        invalid("UpdateFolderRequest", "{}")
        valid("UpdateFolderRequest", """{"name":"New"}""")
    }

    @Test
    fun `tag requests - a partial date or null, up to 50 people`() {
        valid("SetTagsRequest", """{"capturedOn":{"year":2010,"month":6},"people":["Ana"]}""")
        valid("SetTagsRequest", """{"capturedOn":null,"people":[]}""")
        invalid("SetTagsRequest", """{"capturedOn":{"year":2010,"day":3},"people":[]}""")
        invalid("SetTagsRequest", """{"capturedOn":null,"people":[${List(51) { "\"A\"" }.joinToString(",")}]}""")
        invalid("SetTagsRequest", """{"people":[]}""")
        invalid("SetTagsRequest", """{"capturedOn":null,"people":["${"x".repeat(81)}"]}""")
    }

    @Test
    fun `blob ids are store ids, never paths`() {
        valid("BlobId", "\"$blobId\"", store)
        invalid("BlobId", "\"../../x\"", store)
        invalid("BlobId", "\"${blobId.uppercase()}\"", store)
    }

    @Test
    fun `requests - path, query and body are checked`() {
        assertEquals(emptyList(), api.checkRequest(SpecRequest("GET", "/api/folders/$root/assets", mapOf("limit" to listOf("50")))))
        assertTrue(api.checkRequest(SpecRequest("GET", "/api/folders/$root/assets", mapOf("limit" to listOf("501")))).isNotEmpty())
        assertTrue(api.checkRequest(SpecRequest("GET", "/api/folders/$root/assets", mapOf("limit" to listOf("ten")))).isNotEmpty())
        assertTrue(api.checkRequest(SpecRequest("GET", "/api/folders/$root/assets", mapOf("page" to listOf("2")))).isNotEmpty())
        assertTrue(api.checkRequest(SpecRequest("GET", "/api/folders/not-a-uuid/assets")).isNotEmpty())
        val body = """{"parentId":"$root","name":"Trips"}""".toByteArray()
        assertEquals(emptyList(), api.checkRequest(SpecRequest("POST", "/api/folders", contentType = "application/json", body = body)))
        assertTrue(api.checkRequest(SpecRequest("POST", "/api/folders", contentType = "text/plain", body = body)).isNotEmpty())
        assertTrue(api.checkRequest(SpecRequest("POST", "/api/folders")).isNotEmpty())
        assertTrue(api.checkRequest(SpecRequest("GET", "/api/me", contentType = "application/json", body = body)).isNotEmpty())
    }

    @Test
    fun `store chunk requests need an offset and a size within the chunk limit`() {
        val path = "/uploads/$root"
        val chunk = ByteArray(10)
        val headers = mapOf("Upload-Offset" to "0")
        assertEquals(emptyList(), store.checkRequest(SpecRequest("PATCH", path, headers = headers, contentType = "application/offset+octet-stream", body = chunk)))
        assertTrue(store.checkRequest(SpecRequest("PATCH", path, contentType = "application/offset+octet-stream", body = chunk)).isNotEmpty())
        assertTrue(store.checkRequest(SpecRequest("PATCH", path, headers = mapOf("Upload-Offset" to "-1"), contentType = "application/offset+octet-stream", body = chunk)).isNotEmpty())
        assertEquals(emptyList(), store.checkRequest(SpecRequest("GET", "/blobs/$blobId/poster", mapOf("grant" to listOf("g"), "download" to listOf("1")))))
        assertTrue(store.checkRequest(SpecRequest("GET", "/blobs/$blobId/thumbnail")).isNotEmpty())
    }

    @Test
    fun `responses - documented status, body and headers`() {
        val health = SpecRequest("GET", "/api/health")
        assertEquals(emptyList(), api.checkResponse(health, json("""{"status":"ok"}""")))
        assertTrue(api.checkResponse(health, json("""{"status":"ok","host":"x"}""")).isNotEmpty())
        assertTrue(api.checkResponse(health, json("""{"status":"ok"}""", status = 201)).isNotEmpty())
        assertTrue(api.checkResponse(health, SpecResponse(200, mapOf("Content-Type" to listOf("text/html")), "<p>".toByteArray())).isNotEmpty())

        val status = SpecRequest("GET", "/api/status")
        val unknown = """{"state":"unknown","checkedAt":null,"maxAgeSeconds":60}"""
        assertTrue(api.checkResponse(status, json(unknown)).any { "Cache-Control" in it })
        assertEquals(emptyList(), api.checkResponse(status, json(unknown, headers = mapOf("Cache-Control" to listOf("private, max-age=0")))))

        val error = """{"error":{"code":"not_found","message":"Not found."}}"""
        assertEquals(emptyList(), api.checkResponse(SpecRequest("GET", "/api/assets/$root"), json(error, status = 404)))
        assertTrue(api.checkResponse(SpecRequest("GET", "/api/assets/$root"), json("""{"error":{"code":"nope","message":""}}""", status = 404)).isNotEmpty())

        val deleted = SpecRequest("DELETE", "/blobs/$blobId")
        assertEquals(emptyList(), store.checkResponse(deleted, SpecResponse(204, emptyMap(), ByteArray(0))))
        assertTrue(store.checkResponse(deleted, SpecResponse(204, emptyMap(), "x".toByteArray())).isNotEmpty())

        val offset = SpecRequest("HEAD", "/uploads/$root")
        assertTrue(store.checkResponse(offset, SpecResponse(200, emptyMap(), ByteArray(0))).isNotEmpty())
        assertEquals(
            emptyList(),
            store.checkResponse(offset, SpecResponse(200, mapOf("Upload-Offset" to listOf("0"), "Upload-Length" to listOf("5")), ByteArray(0))),
        )
    }

    @Test
    fun `asset answers must carry every field and nothing else`() {
        val asset = """
            {"id":"$root","folderId":"$root","name":"a.jpg","kind":"image","mime":"image/jpeg","size":1,
             "uploadedAt":"2026-01-01T00:00:00.000Z","uploaderSub":"s","uploaderEmail":"a@example.com",
             "capturedOn":null,"capturedOnSource":null,"people":[],"derivative":"not-needed"}
        """.trimIndent()
        valid("Asset", asset)
        invalid("Asset", asset.replace("\"capturedOn\":null,", ""))
        invalid("Asset", asset.replace("\"image/jpeg\"", "\"text/html\""))
        invalid("Asset", asset.replace("\"2026-01-01T00:00:00.000Z\"", "\"yesterday\""))
        invalid("Asset", asset.replace("}", ",\"path\":\"x\"}"))
    }

    @Test
    fun `coverage - served routes and spec operations line up both ways`() {
        val served = api.operations.map { "${it.method} ${it.pathTemplate}" }.toSet()
        assertEquals(emptyList(), SpecCoverage.problems(api, served))
        assertEquals(listOf("GET /api/debug is served but not in api.yaml"), SpecCoverage.problems(api, served + "GET /api/debug"))
        assertEquals(listOf("health (GET /api/health) is in api.yaml but not served"), SpecCoverage.problems(api, served - "GET /api/health"))
    }
}
