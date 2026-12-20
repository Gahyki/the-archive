package archive.api.access

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration(proxyBeanMethods = false)
class AccessConfig {
    @Bean
    fun accessPolicy(): AccessPolicy = ArchiveAccess
}
