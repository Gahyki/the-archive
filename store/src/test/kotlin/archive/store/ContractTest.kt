package archive.store

import archive.openapi.OpenApiSpec
import archive.store.contract.AcceptedMime
import archive.store.contract.AssetKind
import archive.store.contract.BlobIds
import archive.store.contract.BlobInfo
import archive.store.contract.DerivativeState
import archive.store.contract.ErrorCode
import archive.store.contract.PartialDate
import archive.store.contract.PartialDates
import archive.store.contract.RenditionInfo
import archive.store.contract.RenditionName
import archive.store.contract.Renditions
import archive.store.service.Bytes
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContractTest {
    private val spec = OpenApiSpec.store
    private val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    @Test
    fun `every enum matches its schema in the spec`() {
        assertEquals(spec.schemaEnum("AcceptedMime"), AcceptedMime.entries.map { it.wire })
        assertEquals(spec.schemaEnum("AssetKind"), AssetKind.entries.map { it.wire })
        assertEquals(spec.schemaEnum("DerivativeState"), DerivativeState.entries.map { it.wire })
        assertEquals(spec.schemaEnum("RenditionName"), RenditionName.entries.map { it.wire })
        assertEquals(spec.schemaEnum("ErrorCode"), ErrorCode.entries.map { it.wire })
    }

    @Test
    fun `blob info written as JSON fits the spec, with and without copies`() {
        val plain = BlobInfo(
            blobId = "0123456789abcdef0123456789abcdef", kind = AssetKind.VIDEO, mime = AcceptedMime.QUICKTIME, size = 10,
            capturedOn = null, derivative = DerivativeState.PENDING, renditions = Renditions(RenditionInfo("video/quicktime", 10)),
        )
        assertEquals(emptyList(), spec.checkSchema("BlobInfo", json.writeValueAsString(plain)))
        val ready = plain.copy(
            capturedOn = PartialDate(2019, 7, 4),
            derivative = DerivativeState.READY,
            renditions = Renditions(RenditionInfo("video/quicktime", 10), RenditionInfo("video/mp4", 8), RenditionInfo("image/jpeg", 2)),
        )
        assertEquals(emptyList(), spec.checkSchema("BlobInfo", json.writeValueAsString(ready)))
        assertEquals(emptyList(), spec.checkSchema("PartialDate", json.writeValueAsString(PartialDate(2019))))
    }

    @Test
    fun `sniffed types fit the declared ones as the shared cases say`() {
        val cases = json.readTree(javaClass.getResource("/openapi/cases/formats.json")!!.readText())
        for (case in cases.path("sniffedFitsDeclared").values()) {
            val declared = AcceptedMime.fromWire(case.path("declared").asString())!!
            val sniffed = AcceptedMime.fromWire(case.path("sniffed").asString())!!
            assertEquals(case.path("fits").asBoolean(), AcceptedMime.sniffedFitsDeclared(declared, sniffed), case.toString())
        }
    }

    @Test
    fun `capture dates the store reads follow the shared partial-date rules`() {
        val cases = json.readTree(javaClass.getResource("/openapi/cases/partial-dates.json")!!.readText())
        for ((group, valid) in listOf("valid" to true, "invalid" to false)) {
            for (case in cases.path(group).values()) {
                val date = PartialDate(case.path("year").asInt(), case.get("month")?.asInt(), case.get("day")?.asInt())
                assertEquals(valid, PartialDates.isValid(date), case.toString())
            }
        }
    }

    @Test
    fun `sizes in messages follow the shared cases`() {
        val cases = json.readTree(javaClass.getResource("/openapi/cases/bytes.json")!!.readText())
        for (case in cases.path("sizes").values()) {
            assertEquals(case.path("text").asString(), Bytes.format(case.path("bytes").asLong()), case.toString())
        }
    }

    @Test
    fun `blob ids are 32 lowercase hex, never paths`() {
        assertTrue(BlobIds.isValid("0123456789abcdef0123456789abcdef"))
        for (bad in listOf("../x", "0123456789ABCDEF0123456789ABCDEF", "0123456789abcdef0123456789abcde", "")) {
            assertFalse(BlobIds.isValid(bad), bad)
        }
    }
}
