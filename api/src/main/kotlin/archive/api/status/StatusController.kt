package archive.api.status

import archive.api.contract.Account
import archive.api.contract.StatusResponse
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * GET /api/status, for admitted accounts only (the filter chain refuses the
 * rest before this runs, so a refused caller never causes a check). The
 * answer is private: a CDN caches by URL, so a shared copy would reach
 * callers who aren't signed in.
 */
@RestController
class StatusController(private val monitor: StatusMonitor, private val clock: Clock) {
    @GetMapping("/api/status")
    fun status(@Suppress("UNUSED_PARAMETER") account: Account, response: HttpServletResponse): StatusResponse {
        val body = monitor.current()
        response.setHeader("Cache-Control", cacheControl(body, clock.instant()))
        return body
    }

    companion object {
        /** max-age is the whole seconds until the entry is stale: 0 for unknown or stale (served while another caller checks). */
        fun cacheControl(body: StatusResponse, now: Instant): String {
            val checkedAt = body.checkedAt
            if (checkedAt == null || !StatusMonitor.isFresh(checkedAt, now)) {
                return "private, max-age=0"
            }
            val left = StatusMonitor.MAX_AGE.minus(Duration.between(checkedAt, now))
            return "private, max-age=${minOf(StatusMonitor.MAX_AGE.seconds, left.seconds)}"
        }
    }
}
