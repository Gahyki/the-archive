package archive.api.contract

import java.text.Normalizer
import java.util.Locale

/**
 * The one listing order: assets with capturedOn first, newest first (a
 * year-only date after the full dates of that year); then assets without it.
 * Whenever capturedOn doesn't decide (equal dates, or none), the newest
 * upload comes first. Then the name (NameOrder), then the exact name, then
 * the id. The web keeps the same order (web/src/contract/sort.ts); both run
 * the cases in openapi/cases/sort.json.
 */
object AssetOrder {
    /** The fields the order reads, so rows can be sorted before they become Assets. */
    interface Sortable {
        val sortId: String
        val sortName: String
        val sortUploadedAtMillis: Long
        val sortCapturedOn: PartialDate?
    }

    val COMPARATOR: Comparator<Sortable> = Comparator { a, b ->
        val dateA = a.sortCapturedOn
        val dateB = b.sortCapturedOn
        when {
            dateA != null && dateB != null ->
                PartialDate.NEWEST_FIRST.compare(dateA, dateB).takeIf { it != 0 }
                    ?: uploadsNewestFirst(a, b).takeIf { it != 0 }
                    ?: names(a, b)
            dateA != null -> -1
            dateB != null -> 1
            else -> uploadsNewestFirst(a, b).takeIf { it != 0 } ?: names(a, b)
        }
    }

    private fun uploadsNewestFirst(a: Sortable, b: Sortable): Int = b.sortUploadedAtMillis.compareTo(a.sortUploadedAtMillis)

    private fun names(a: Sortable, b: Sortable): Int =
        NameOrder.compare(a.sortName, b.sortName).takeIf { it != 0 }
            ?: a.sortName.compareTo(b.sortName).takeIf { it != 0 }
            ?: a.sortId.compareTo(b.sortId)
}

/**
 * Names in a plain order the web repeats exactly: lower case, accents and
 * other marks dropped (NFKD), then character by character by UTF-16 code,
 * except that runs of ASCII digits compare as numbers.
 */
internal object NameOrder : Comparator<String> {
    private val MARKS = Regex("\\p{M}+")

    fun fold(name: String): String = Normalizer.normalize(name.lowercase(Locale.ROOT), Normalizer.Form.NFKD).replace(MARKS, "")

    override fun compare(a: String, b: String): Int {
        val x = fold(a)
        val y = fold(b)
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            if (isDigit(x[i]) && isDigit(y[j])) {
                val endX = digitsEnd(x, i)
                val endY = digitsEnd(y, j)
                val byNumber = compareNumbers(x.substring(i, endX), y.substring(j, endY))
                if (byNumber != 0) {
                    return byNumber
                }
                i = endX
                j = endY
            } else {
                if (x[i] != y[j]) {
                    return x[i].compareTo(y[j])
                }
                i += 1
                j += 1
            }
        }
        return (x.length - i).compareTo(y.length - j)
    }

    private fun isDigit(c: Char) = c in '0'..'9'

    private fun digitsEnd(text: String, start: Int): Int {
        var end = start
        while (end < text.length && isDigit(text[end])) {
            end += 1
        }
        return end
    }

    private fun compareNumbers(x: String, y: String): Int {
        val a = x.trimStart('0')
        val b = y.trimStart('0')
        return if (a.length != b.length) a.length.compareTo(b.length) else a.compareTo(b)
    }
}
