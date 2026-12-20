package archive.api.contract

import com.fasterxml.jackson.annotation.JsonValue
import java.time.Instant

/** on: the store answered /health. off: it didn't, in time. unknown: not checked yet. */
enum class StatusState(@get:JsonValue val wire: String) {
    ON("on"),
    OFF("off"),
    UNKNOWN("unknown"),
}

/** checkedAt: when the store was last checked; null before the first check. */
data class StatusResponse(val state: StatusState, val checkedAt: Instant?, val maxAgeSeconds: Int = MAX_AGE_SECONDS) {
    companion object {
        /** An entry older than this triggers one new check. */
        const val MAX_AGE_SECONDS = 60
    }
}
