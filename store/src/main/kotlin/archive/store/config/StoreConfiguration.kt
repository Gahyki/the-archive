package archive.store.config

import archive.store.derivatives.FfmpegSetup
import archive.store.derivatives.Transcoder
import archive.store.disk.Syncs
import archive.store.http.JsonErrorPages
import archive.store.service.DiskSpace
import archive.store.service.Store
import archive.store.service.StoreTuning
import org.slf4j.LoggerFactory
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.env.Environment
import tools.jackson.module.kotlin.KotlinModule
import java.net.InetAddress
import java.nio.file.Path
import java.time.Clock

@Configuration(proxyBeanMethods = false)
class StoreConfiguration {
    @Bean
    fun storeConfig(environment: Environment): StoreConfig = StoreConfig.from(Settings { name -> environment.getProperty(name) })

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun jsonErrorPages() = JsonErrorPages()

    @Bean
    fun bindAddress(config: StoreConfig, environment: Environment) = BindAddress(config, environment)

    @Bean
    fun kotlinJson() = JsonMapperBuilderCustomizer { builder -> builder.addModule(KotlinModule.Builder().build()) }

    @Bean
    fun diskSpace(): DiskSpace = DiskSpace.FILE_SYSTEM

    @Bean
    fun storeTuning() = StoreTuning()

    @Bean
    fun syncs(): Syncs = Syncs.Disk

    /** ffmpeg from FFMPEG_PATH or PATH, if it runs and has the encoders; otherwise copies wait ("no playable copy yet"). */
    @Bean
    fun transcoder(config: StoreConfig): Transcoder {
        val setup = FfmpegSetup.detect(config.ffmpegPath, System.getenv("PATH"), Path.of("").toAbsolutePath())
        LoggerFactory.getLogger(StoreConfiguration::class.java).info("Archive store: {}", setup.note)
        return setup.transcoder
    }

    @Bean
    fun store(config: StoreConfig, transcoder: Transcoder, clock: Clock, diskSpace: DiskSpace, tuning: StoreTuning, syncs: Syncs): Store =
        Store.open(config, transcoder, clock, diskSpace, tuning, syncs)
}

/** The listener binds HOST (127.0.0.1 when unset or blank). The port is ARCHIVE_STORE_PORT unless server.port is set. */
class BindAddress(private val config: StoreConfig, private val environment: Environment) :
    WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {
    override fun customize(factory: TomcatServletWebServerFactory) {
        factory.address = InetAddress.getByName(config.host)
        if (environment.getProperty("server.port") == null) {
            factory.port = config.port
        }
    }

    override fun getOrder() = Ordered.LOWEST_PRECEDENCE
}
