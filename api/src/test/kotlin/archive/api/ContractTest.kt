package archive.api

import archive.api.contract.AcceptedMime
import archive.api.contract.Asset
import archive.api.contract.AssetKind
import archive.api.contract.AssetOrder
import archive.api.contract.CapturedOnSource
import archive.api.contract.DerivativeState
import archive.api.contract.DisplayNames
import archive.api.contract.ErrorCode
import archive.api.contract.InvalidInput
import archive.api.contract.PartialDate
import archive.api.contract.PersonNames
import archive.api.contract.Role
import archive.api.contract.SetTagsRequest
import archive.api.contract.StatusState
import archive.api.contract.UpdateFolderRequest
import archive.api.contract.UploadStatus
import archive.api.contract.Uuids
import archive.api.contract.Visibility
import archive.api.tags.TagService
import archive.api.testing.TestJson
import archive.api.uploads.ByteSizes
import archive.openapi.OpenApiSpec
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The Kotlin contract against openapi/api.yaml and the cases the web runs too (openapi/cases). */
class ContractTest {
    private val spec = OpenApiSpec.api
    private val json = TestJson.mapper

    private fun cases(name: String): JsonNode = json.readTree(javaClass.getResource("/openapi/cases/$name")!!.readText())

    private fun date(node: JsonNode): PartialDate? =
        if (node.isNull) null else PartialDate(node.path("year").asInt(), node.get("month")?.asInt(), node.get("day")?.asInt())

    @Test
    fun `every enum matches its schema in the spec`() {
        assertEquals(spec.schemaEnum("AcceptedMime"), AcceptedMime.entries.map { it.wire })
        assertEquals(spec.schemaEnum("AssetKind"), AssetKind.entries.map { it.wire })
        assertEquals(spec.schemaEnum("DerivativeState"), DerivativeState.entries.map { it.wire })
        assertEquals(spec.schemaEnum("CapturedOnSource"), CapturedOnSource.entries.map { it.wire })
        assertEquals(spec.schemaEnum("ErrorCode"), ErrorCode.entries.map { it.wire })
        assertEquals(spec.schemaEnum("Role"), Role.entries.map { it.wire })
        assertEquals(spec.schemaEnum("Visibility"), Visibility.entries.map { it.wire })
        assertEquals(spec.schemaEnum("StatusState"), StatusState.entries.map { it.wire })
        assertEquals(spec.schemaEnum("UploadStatus"), UploadStatus.entries.map { it.wire })
    }

    @Test
    fun `DTOs written as JSON fit their schemas`() {
        val asset = Asset(
            id = UUID.randomUUID(), folderId = UUID.randomUUID(), name = "a.jpg", kind = AssetKind.IMAGE,
            mime = AcceptedMime.JPEG, size = 12, uploadedAt = Instant.parse("2026-01-01T00:00:00.123456Z"),
            uploaderSub = "s", uploaderEmail = "a@example.com", capturedOn = PartialDate(2010, 6),
            capturedOnSource = CapturedOnSource.FILE, people = emptyList(), derivative = DerivativeState.NOT_NEEDED,
        )
        assertEquals(emptyList(), spec.checkSchema("Asset", json.writeValueAsString(asset)))
        val undated = asset.copy(capturedOn = null, capturedOnSource = null)
        assertEquals(emptyList(), spec.checkSchema("Asset", json.writeValueAsString(undated)))
    }

    @Test
    fun `future dates follow the shared cases`() {
        val future = cases("partial-dates.json").path("future")
        val now = Instant.parse(future.path("now").asString())
        for (case in future.path("cases").values()) {
            assertEquals(case.path("future").asBoolean(), TagService.isInTheFuture(date(case.path("date"))!!, now), case.toString())
        }
    }

    @Test
    fun `sizes follow the shared cases`() {
        for (case in cases("bytes.json").path("sizes").values()) {
            assertEquals(case.path("text").asString(), ByteSizes.format(case.path("bytes").asLong()), case.toString())
        }
    }

    @Test
    fun `partial dates follow the shared cases`() {
        val cases = cases("partial-dates.json")
        for (node in cases.path("valid").values()) {
            date(node)!!.validated("capturedOn")
        }
        for (node in cases.path("invalid").values()) {
            assertFailsWith<InvalidInput>(node.toString()) { date(node)!!.validated("capturedOn") }
        }
        val order = cases.path("newestFirst")
        val sorted = order.path("input").values().map { date(it)!! }.sortedWith(PartialDate.NEWEST_FIRST)
        assertEquals(order.path("expected").values().map { date(it)!! }, sorted)
    }

    @Test
    fun `partial dates from nullable columns`() {
        assertNull(PartialDate.fromParts(null, null, null))
        assertEquals(PartialDate(2010), PartialDate.fromParts(2010, null, null))
        assertEquals(PartialDate(2010, 6, 15), PartialDate.fromParts(2010, 6, 15))
        assertEquals(PartialDate(2010), PartialDate.fromParts(2010, null, 15))
    }

    @Test
    fun `names follow the shared cases`() {
        val cases = cases("names.json")
        for (case in cases.path("displayNames").path("valid").values()) {
            assertEquals(case.path("output").asString(), DisplayNames.normalize(case.path("input").asString()))
        }
        for (bad in cases.path("displayNames").path("invalid").values()) {
            assertFailsWith<InvalidInput>(bad.toString()) { DisplayNames.normalize(bad.asString()) }
        }
        val people = cases.path("personNames")
        for (case in people.path("normalize").values()) {
            assertEquals(case.path("output").asString(), PersonNames.normalize(case.path("input").asString()))
        }
        for (pair in people.path("sameKey").values()) {
            assertEquals(PersonNames.key(pair[0].asString()), PersonNames.key(pair[1].asString()), pair.toString())
        }
        for (pair in people.path("differentKey").values()) {
            assertNotEquals(PersonNames.key(pair[0].asString()), PersonNames.key(pair[1].asString()), pair.toString())
        }
        for (good in people.path("valid").values()) {
            PersonNames.validated(good.asString(), "people.0")
        }
        for (bad in people.path("invalid").values()) {
            assertFailsWith<InvalidInput>(bad.toString()) { PersonNames.validated(bad.asString(), "people.0") }
        }
    }

    @Test
    fun `the listing order follows the shared cases`() {
        for (case in cases("sort.json").path("cases").values()) {
            val items = case.path("assets").values().map { node ->
                object : AssetOrder.Sortable {
                    override val sortId = node.path("id").asString()
                    override val sortName = node.path("name").asString()
                    override val sortUploadedAtMillis = Instant.parse(node.path("uploadedAt").asString()).toEpochMilli()
                    override val sortCapturedOn = date(node.path("capturedOn"))
                }
            }
            val sorted = items.sortedWith(AssetOrder.COMPARATOR)
            val name = case.path("name").asString()
            assertEquals(case.path("expected").values().map { it.asString() }, sorted.map { it.sortName }, name)
            case.get("expectedIds")?.let { ids -> assertEquals(ids.values().map { it.asString() }, sorted.map { it.sortId }, name) }
            assertEquals(sorted, items.reversed().sortedWith(AssetOrder.COMPARATOR), "$name: the order is total")
        }
    }

    @Test
    fun `sniffed types fit the declared ones as the shared cases say`() {
        for (case in cases("formats.json").path("sniffedFitsDeclared").values()) {
            val declared = AcceptedMime.fromWire(case.path("declared").asString())!!
            val sniffed = AcceptedMime.fromWire(case.path("sniffed").asString())!!
            assertEquals(case.path("fits").asBoolean(), AcceptedMime.sniffedFitsDeclared(declared, sniffed), case.toString())
        }
    }

    @Test
    fun `requests are validated and normalized, with field names in the message`() {
        assertEquals("parentId: Use an id from Archive.", assertFailsWith<InvalidInput> { Uuids.parse("0-0-0-0-0", "parentId") }.message)
        assertEquals("body: Send a new name or a new parent.", assertFailsWith<InvalidInput> { UpdateFolderRequest().validated() }.message)
        val tags = SetTagsRequest(PartialDate(2010, 6), listOf("  Ana   B ")).validated()
        assertEquals(listOf("Ana B"), tags.people)
        assertEquals(
            "capturedOn.day: A day needs a month.",
            assertFailsWith<InvalidInput> { SetTagsRequest(PartialDate(2010, null, 3), emptyList()).validated() }.message,
        )
        assertFailsWith<InvalidInput> { SetTagsRequest(null, List(51) { "A" }).validated() }
    }
}
