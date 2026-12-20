package archive.api.assets

import archive.api.contract.AssetOrder
import archive.api.contract.DisplayNames
import archive.api.contract.InvalidInput
import archive.api.contract.PartialDate
import archive.api.contract.Uuids
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.util.Base64

/** Where a page ends: the sort key of its last asset. The next page starts after it. */
data class CursorPosition(val id: String, val name: String, val uploadedAt: Instant, val capturedOn: PartialDate?) :
    AssetOrder.Sortable {
    override val sortId get() = id
    override val sortName get() = name
    override val sortUploadedAtMillis get() = uploadedAt.toEpochMilli()
    override val sortCapturedOn get() = capturedOn
}

/** nextCursor: base64url JSON {i, n, u, c}, as the reference wrote it. Opaque to the web. */
object Cursor {
    private val json: JsonMapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
    private val FIELDS = setOf("i", "n", "u", "c")
    private val DATE_FIELDS = setOf("year", "month", "day")

    /** Years 1 to 9999, as the reference's four-digit form allowed; past them Postgres and epoch millis overflow. */
    private val EARLIEST = LocalDate.of(1, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant()
    private val END = LocalDate.of(10000, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant()

    fun encode(asset: AssetOrder.Sortable): String {
        val body = linkedMapOf(
            "i" to asset.sortId,
            "n" to asset.sortName,
            "u" to Instant.ofEpochMilli(asset.sortUploadedAtMillis).toString(),
            "c" to asset.sortCapturedOn,
        )
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(body))
    }

    /** null when the text isn't a cursor this api made. */
    fun decode(text: String): CursorPosition? {
        val node = try {
            json.readTree(Base64.getUrlDecoder().decode(text))
        } catch (_: Exception) {
            return null
        }
        if (node == null || !node.isObject || node.propertyNames().toSet() != FIELDS) {
            return null
        }
        val id = node.get("i")
        val name = node.get("n")
        val uploadedAt = node.get("u")
        if (!id.isString || !name.isString || !uploadedAt.isString || name.asString().length > DisplayNames.MAX_LENGTH) {
            return null
        }
        return try {
            val instant = Instant.parse(uploadedAt.asString())
            if (instant < EARLIEST || instant >= END) {
                return null
            }
            CursorPosition(Uuids.parse(id.asString(), "cursor").toString(), name.asString(), instant, date(node.get("c")))
        } catch (_: InvalidInput) {
            null
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun date(node: JsonNode): PartialDate? {
        if (node.isNull) {
            return null
        }
        val fields = if (node.isObject) node.propertyNames().toSet() else emptySet()
        if (!node.isObject || "year" !in fields || !DATE_FIELDS.containsAll(fields) || fields.any { !node.get(it).isInt }) {
            throw InvalidInput("cursor", "Not a date.")
        }
        return PartialDate(node.get("year").asInt(), node.get("month")?.asInt(), node.get("day")?.asInt()).validated("cursor")
    }
}
