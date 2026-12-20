package archive.store.health

import archive.store.contract.HealthResponse
import archive.store.routes.Json
import archive.store.service.Store
import jakarta.servlet.http.HttpServletResponse
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.json.JsonMapper

/**
 * Open to anyone who can reach the store, so the body is always exactly
 * {"status":"ok"}: no hostname, OS, version, uptime, sizes or activity. 503
 * store_unavailable when the data dir isn't this store's disk any more.
 */
@RestController
class HealthController(private val store: Store, private val json: JsonMapper) {
    @GetMapping("/health")
    fun health(response: HttpServletResponse) {
        store.checkDisk()
        Json.write(response, json, HealthResponse())
    }
}
