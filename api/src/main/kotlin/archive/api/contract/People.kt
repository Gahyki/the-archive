package archive.api.contract

import java.text.Normalizer
import java.util.UUID

data class Person(val id: UUID, val name: String)

data class PeopleListResponse(val people: List<Person>)

/** People are tagged by name; two names with the same key are the same person. */
object PersonNames {
    const val MAX_LENGTH = 80
    const val MAX_PER_ASSET = 50
    const val DEFAULT_LIMIT = 20
    const val MAX_LIMIT = 50

    private val RUNS_OF_WHITESPACE = Regex("[$JS_WHITESPACE]+")

    /** The stored, displayed form: NFC, single spaces, trimmed. */
    fun normalize(name: String): String = jsTrim(nfc(name).replace(RUNS_OF_WHITESPACE, " "))

    fun key(name: String): String = Normalizer.normalize(normalize(name), Normalizer.Form.NFKC).lowercase()

    /** The normalized name, or InvalidInput with a message for people. */
    fun validated(value: String?, field: String): String {
        val name = normalize(value ?: throw InvalidInput(field, "Enter a name."))
        when {
            name.isEmpty() -> throw InvalidInput(field, "Enter a name.")
            name.length > MAX_LENGTH -> throw InvalidInput(field, "Use at most $MAX_LENGTH characters.")
            hasControlCharacters(name) -> throw InvalidInput(field, "Names cannot contain control characters.")
        }
        return name
    }
}
