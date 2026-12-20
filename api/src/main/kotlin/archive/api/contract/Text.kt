package archive.api.contract

import java.text.Normalizer
import java.util.UUID

/** The same whitespace as JavaScript's trim() and \s, so the web and the api normalize names alike. */
internal const val JS_WHITESPACE = "\\t\\n\\u000B\\f\\r \\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF"

private val EDGE_WHITESPACE = Regex("^[$JS_WHITESPACE]+|[$JS_WHITESPACE]+$")
private val CONTROL_CHARACTERS = Regex("[\\p{Cc}\\p{Cs}]")
private val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

internal fun jsTrim(text: String): String = text.replace(EDGE_WHITESPACE, "")

internal fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)

/** Control characters, and half of a UTF-16 pair, which Postgres would store as "?". */
fun hasControlCharacters(text: String): Boolean = CONTROL_CHARACTERS.containsMatchIn(text)

/** A refusal of a request field: 400 invalid_request, "<field>: <message>". */
class InvalidInput(val field: String, message: String) : RuntimeException("$field: $message")

object Uuids {
    /** A canonical 8-4-4-4-12 UUID; anything else (Jackson's lenient forms included) is refused. */
    fun parse(value: String?, field: String): UUID {
        if (value == null || !CANONICAL_UUID.matches(value)) {
            throw InvalidInput(field, "Use an id from Archive.")
        }
        return UUID.fromString(value)
    }
}

/** A folder or asset name. Display only: never used as a path anywhere. */
object DisplayNames {
    /** In UTF-16 units, like the web's own check. */
    const val MAX_LENGTH = 255

    /** The stored form (NFC, trimmed), or InvalidInput with a message for people. */
    fun normalize(value: String?, field: String = "name"): String {
        val name = jsTrim(nfc(value ?: throw InvalidInput(field, "Enter a name.")))
        when {
            name.isEmpty() -> throw InvalidInput(field, "Enter a name.")
            name.length > MAX_LENGTH ->
                throw InvalidInput(field, "Use at most $MAX_LENGTH characters.")
            hasControlCharacters(name) || name.contains('/') || name.contains('\\') ->
                throw InvalidInput(field, "Names cannot contain / or \\ or control characters.")
            name == "." || name == ".." -> throw InvalidInput(field, "Choose a different name.")
        }
        return name
    }
}
