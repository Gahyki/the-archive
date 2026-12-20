package archive.api.uploads

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.util.Locale

/** Sizes for people, 1024-based and labelled like Windows and Google Drive, as the web shows them: "512 bytes", "1.5 MB". */
object ByteSizes {
    private val UNITS = listOf("KB", "MB", "GB", "TB")

    fun format(bytes: Long): String {
        if (bytes < 1024) {
            return if (bytes == 1L) "1 byte" else "$bytes bytes"
        }
        var value = bytes / 1024.0
        var unit = 0
        while (rounded(value) >= 1024 && unit < UNITS.size - 1) {
            value /= 1024
            unit += 1
        }
        val number = NumberFormat.getNumberInstance(Locale.ENGLISH).apply { maximumFractionDigits = if (value < 10) 1 else 0 }
        return "${number.format(rounded(value))} ${UNITS[unit]}"
    }

    /** One decimal under 10, none above, rounding as JavaScript's toFixed does. */
    private fun rounded(amount: Double): Double =
        BigDecimal(amount).setScale(if (amount < 10) 1 else 0, RoundingMode.HALF_UP).toDouble()
}
