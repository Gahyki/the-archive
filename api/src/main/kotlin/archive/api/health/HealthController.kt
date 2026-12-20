package archive.api.health

import archive.api.contract.HealthResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** Says only that the api is up: no version, host, uptime or anything else. */
@RestController
class HealthController {
    @GetMapping("/api/health")
    fun health() = HealthResponse()
}
