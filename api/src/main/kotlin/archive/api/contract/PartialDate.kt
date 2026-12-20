package archive.api.contract

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import java.time.YearMonth

/** When the thing was made (the photo taken): a year, a year and month, or a full date. Never a time. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PartialDate(
    val year: Int,
    @param:JsonSetter(nulls = Nulls.FAIL) val month: Int? = null,
    @param:JsonSetter(nulls = Nulls.FAIL) val day: Int? = null,
) {
    /** This date, or InvalidInput naming the first problem. */
    fun validated(field: String): PartialDate {
        if (year !in MIN_YEAR..MAX_YEAR) {
            throw InvalidInput("$field.year", "Use a year from $MIN_YEAR to $MAX_YEAR.")
        }
        if (month != null && month !in 1..12) {
            throw InvalidInput("$field.month", "Use a month from 1 to 12.")
        }
        if (day != null) {
            if (month == null) {
                throw InvalidInput("$field.day", "A day needs a month.")
            }
            if (day !in 1..31) {
                throw InvalidInput("$field.day", "Use a day from 1 to 31.")
            }
            if (day > daysInMonth(year, month)) {
                throw InvalidInput("$field.day", "That month has fewer days.")
            }
        }
        return this
    }

    companion object {
        const val MIN_YEAR = 1000
        const val MAX_YEAR = 9999

        fun daysInMonth(year: Int, month: Int): Int = YearMonth.of(year, month).lengthOfMonth()

        /** From nullable columns; null without a year, and a day without a month is dropped. */
        fun fromParts(year: Int?, month: Int?, day: Int?): PartialDate? {
            if (year == null) {
                return null
            }
            return PartialDate(year, month, if (month == null) null else day).validated("date")
        }

        /** Newest first; a less precise date sorts after the more precise dates it contains. */
        val NEWEST_FIRST: Comparator<PartialDate> = Comparator { a, b ->
            when {
                a.year != b.year -> b.year.compareTo(a.year)
                a.month == null || b.month == null -> precisionOrder(a.month, b.month)
                a.month != b.month -> b.month.compareTo(a.month)
                a.day == null || b.day == null -> precisionOrder(a.day, b.day)
                else -> b.day.compareTo(a.day)
            }
        }

        private fun precisionOrder(a: Int?, b: Int?): Int = when {
            a == null && b == null -> 0
            a == null -> 1
            b == null -> -1
            else -> 0
        }
    }
}
