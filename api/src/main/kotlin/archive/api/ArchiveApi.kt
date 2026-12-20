package archive.api

import archive.api.config.DbHints
import archive.api.config.JsonShapeHints
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
import org.springframework.context.annotation.ImportRuntimeHints

/** No built-in user: who calls is decided only by the explicit filter chain. */
@SpringBootApplication(exclude = [UserDetailsServiceAutoConfiguration::class])
@ImportRuntimeHints(JsonShapeHints::class, DbHints::class)
class ArchiveApi

/** Every setting comes from env only: the command line sets nothing. */
fun main() {
    runApplication<ArchiveApi> { setAddCommandLineProperties(false) }
}
