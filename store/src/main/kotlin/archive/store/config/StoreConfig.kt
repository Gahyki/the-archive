package archive.store.config

import archive.store.contract.StoreLimits
import java.net.InetAddress
import java.net.URI
import java.nio.file.Path

/** Reads one setting by its env name; null when unset. */
fun interface Settings {
    fun get(name: String): String?
}

/**
 * The store's settings, all from env. On the PC they live only in its own
 * gitignored .env: the data dir and anything else about the machine are never
 * written anywhere else.
 */
data class StoreConfig(
    /** The address the store listens on: 127.0.0.1 unless HOST says otherwise. */
    val host: String,
    val port: Int,
    /** Absolute. Blobs, derivatives and partial uploads all live under it. Never sent to anyone. */
    val dataDir: Path,
    /**
     * A missing data dir may be made at start only for the default data/store
     * or a relative ARCHIVE_STORE_DATA_DIR inside the working dir. Any other
     * must be made with init, so a disk that isn't mounted never turns into a
     * new store on the system drive.
     */
    val mayCreateDataDir: Boolean,
    val maxFileBytes: Long,
    val quotaBytes: Long,
    /** Browser origins CORS allows (the web app). */
    val webOrigins: List<String>,
    /** FFMPEG_PATH if set; otherwise the store looks for ffmpeg on PATH. */
    val ffmpegPath: String?,
) {
    override fun toString(): String = "StoreConfig(host=$host, port=$port, maxFileBytes=$maxFileBytes, quotaBytes=$quotaBytes)"

    companion object {
        const val DEFAULT_DATA_DIR = "data/store"

        /** cwd: where a relative ARCHIVE_STORE_DATA_DIR is taken from. */
        fun from(settings: Settings, cwd: Path = Path.of("").toAbsolutePath()): StoreConfig {
            val setting = settings.get("ARCHIVE_STORE_DATA_DIR")?.trim()?.ifEmpty { null }
            val base = cwd.toAbsolutePath().normalize()
            val dataDir = base.resolve(setting ?: DEFAULT_DATA_DIR).normalize()
            return StoreConfig(
                host = Env.bindHost(settings.get("HOST")),
                port = Env.port(settings.get("ARCHIVE_STORE_PORT"), "ARCHIVE_STORE_PORT", Env.DEFAULT_STORE_PORT),
                dataDir = dataDir,
                mayCreateDataDir = (setting == null || !Path.of(setting).isAbsolute) && dataDir != base && dataDir.startsWith(base),
                maxFileBytes = Env.long(settings.get("ARCHIVE_STORE_MAX_FILE_BYTES"), "ARCHIVE_STORE_MAX_FILE_BYTES", StoreLimits.DEFAULT_MAX_FILE_BYTES, 1),
                quotaBytes = Env.long(settings.get("ARCHIVE_STORE_QUOTA_BYTES"), "ARCHIVE_STORE_QUOTA_BYTES", StoreLimits.DEFAULT_QUOTA_BYTES, 1),
                webOrigins = Env.origins(settings.get("ARCHIVE_WEB_ORIGINS"), "ARCHIVE_WEB_ORIGINS", Env.defaultWebOrigins(settings)),
                ffmpegPath = settings.get("FFMPEG_PATH")?.trim()?.ifEmpty { null },
            )
        }
    }
}

/** Env parsing, the same rules as the api's. Messages name the variable, never its value. */
object Env {
    const val DEFAULT_HOST = "127.0.0.1"
    const val DEFAULT_WEB_PORT = 4300
    const val DEFAULT_STORE_PORT = 4302

    fun bindHost(value: String?): String {
        val host = value?.trim()?.ifEmpty { null } ?: return DEFAULT_HOST
        require(runCatching { InetAddress.getByName(host) }.isSuccess) { "HOST must be an address of this machine." }
        return host
    }

    fun port(value: String?, name: String, fallback: Int): Int {
        if (value.isNullOrBlank()) {
            return fallback
        }
        val port = value.trim().toIntOrNull()
        require(port != null && port in 1..65535) { "$name must be a TCP port (1-65535)." }
        return port
    }

    fun long(value: String?, name: String, fallback: Long, minimum: Long): Long {
        if (value.isNullOrBlank()) {
            return fallback
        }
        val parsed = value.trim().toLongOrNull()
        require(parsed != null && parsed >= minimum) { "$name must be an integer of at least $minimum." }
        return parsed
    }

    fun origins(value: String?, name: String, fallback: List<String>): List<String> {
        if (value.isNullOrBlank()) {
            return fallback
        }
        return value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { entry ->
            val uri = runCatching { URI(entry) }.getOrNull()
            val scheme = uri?.scheme
            require(
                (scheme == "http" || scheme == "https") && uri.host != null && uri.rawUserInfo == null &&
                    "${uri.scheme}://${uri.rawAuthority}" == entry,
            ) { "$name entries must be bare http(s) origins, like http://127.0.0.1:4300." }
            entry
        }
    }

    fun defaultWebOrigins(settings: Settings): List<String> {
        val port = port(settings.get("ARCHIVE_WEB_PORT"), "ARCHIVE_WEB_PORT", DEFAULT_WEB_PORT)
        return listOf("http://127.0.0.1:$port", "http://localhost:$port")
    }
}
