package archive.api.http

import archive.api.contract.InvalidInput
import jakarta.servlet.http.HttpServletRequest

/** Query parameters, each read at most once: a repeated one is refused rather than guessed at. */
object QueryParams {
    fun one(request: HttpServletRequest, name: String): String? {
        val values = try {
            request.getParameterValues(name)
        } catch (_: IllegalStateException) {
            // Tomcat's InvalidParameterException: some parameter isn't percent-encoded UTF-8.
            throw InvalidInput("query", "The query could not be read.")
        } ?: return null
        if (values.size != 1) {
            throw InvalidInput(name, "Send it once.")
        }
        return values[0]
    }

    fun int(request: HttpServletRequest, name: String, default: Int, range: IntRange): Int {
        val text = one(request, name) ?: return default
        val value = text.toIntOrNull()
        if (value == null || value !in range) {
            throw InvalidInput(name, "Use a whole number from ${range.first} to ${range.last}.")
        }
        return value
    }
}
