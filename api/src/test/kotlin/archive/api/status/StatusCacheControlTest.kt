package archive.api.status

import archive.api.contract.StatusResponse
import archive.api.contract.StatusState
import kotlin.test.Test
import kotlin.test.assertEquals

class StatusCacheControlTest {
    private fun answer(offsetMs: Long) = StatusResponse(StatusState.OFF, START.plusMillis(offsetMs))

    @Test
    fun `max-age is the whole seconds until the entry is stale, 0 for unknown or stale`() {
        val cases = listOf(
            "unknown" to StatusResponse(StatusState.UNKNOWN, null) to "private, max-age=0",
            "fresh, just checked" to answer(0) to "private, max-age=60",
            "fresh, 20.5 s old" to answer(-20_500) to "private, max-age=39",
            "fresh, 59.5 s old" to answer(-59_500) to "private, max-age=0",
            "stale, exactly 60 s old" to answer(-60_000) to "private, max-age=0",
            "stale, 90 s old" to answer(-90_000) to "private, max-age=0",
            "30 s ahead of the clock (fresh)" to answer(30_000) to "private, max-age=60",
            "10 min ahead of the clock (stale)" to answer(600_000) to "private, max-age=0",
        )
        for ((named, expected) in cases) {
            val (name, body) = named
            assertEquals(expected, StatusController.cacheControl(body, START), name)
        }
    }
}
