package archive.store

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration
import kotlin.system.exitProcess

/** No built-in user: every route but /health checks a grant, and nothing else lets a caller in. */
@SpringBootApplication(exclude = [UserDetailsServiceAutoConfiguration::class])
class ArchiveStore

/** serve (the default), init or info; every setting, the data dir included, comes from env only. */
fun main(args: Array<String>) {
    if (args.isEmpty() || args.contentEquals(arrayOf("serve"))) {
        SpringApplication(ArchiveStore::class.java).apply { setAddCommandLineProperties(false) }.run()
        return
    }
    exitProcess(StoreCli.run(args.toList(), System::getenv, System.out, System.err))
}
