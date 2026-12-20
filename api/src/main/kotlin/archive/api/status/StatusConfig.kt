package archive.api.status

import archive.api.storeclient.StoreClient
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class StatusConfig {
    /** In-process, one entry per api instance. A shared KV for Vercel plugs in here, picked from ApiConfig when its settings are present. */
    @Bean
    fun statusCache(clock: Clock): StatusCache = MemoryStatusCache(clock)

    @Bean
    fun statusTimer(): StatusTimer = SystemStatusTimer

    @Bean
    fun statusMonitor(cache: StatusCache, store: StoreClient, clock: Clock, timer: StatusTimer) =
        StatusMonitor(cache, store::health, clock, timer = timer)
}
