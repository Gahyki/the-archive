package archive.api.config

import archive.api.contract.UploadLimits

/** The api's settings, all from env (see .env.example). */
data class ApiConfig(
    /** The address the api listens on: 127.0.0.1 unless HOST says otherwise. */
    val host: String,
    val port: Int,
    /** DATABASE_URL (postgres://...); the api doesn't start without it. Never logged. */
    val databaseUrl: String?,
    /** The store's URL as browsers reach it; goes into grant answers. */
    val storeUrl: String,
    /** The store's URL as the api reaches it (health, complete, delete). */
    val storeInternalUrl: String,
    /** Origins allowed to send POST, PUT, PATCH and DELETE. */
    val webOrigins: List<String>,
    /** The api refuses to start uploads over this; the store enforces its own cap too. */
    val maxFileBytes: Long,
) {
    override fun toString(): String =
        "ApiConfig(host=$host, port=$port, storeUrl=$storeUrl, webOrigins=$webOrigins, maxFileBytes=$maxFileBytes)"

    companion object {
        fun from(settings: Settings): ApiConfig {
            val storePort = EnvValues.port(settings.get("ARCHIVE_STORE_PORT"), "ARCHIVE_STORE_PORT", EnvValues.DEFAULT_STORE_PORT)
            val storeUrl = EnvValues.httpUrl(settings.get("ARCHIVE_STORE_URL"), "ARCHIVE_STORE_URL", "http://127.0.0.1:$storePort")
            return ApiConfig(
                host = EnvValues.bindHost(settings.get("HOST")),
                port = EnvValues.port(settings.get("ARCHIVE_API_PORT"), "ARCHIVE_API_PORT", EnvValues.DEFAULT_API_PORT),
                databaseUrl = settings.get("DATABASE_URL")?.trim()?.ifEmpty { null },
                storeUrl = storeUrl,
                storeInternalUrl = EnvValues.httpUrl(settings.get("ARCHIVE_STORE_INTERNAL_URL"), "ARCHIVE_STORE_INTERNAL_URL", storeUrl),
                webOrigins = EnvValues.origins(settings.get("ARCHIVE_WEB_ORIGINS"), "ARCHIVE_WEB_ORIGINS", EnvValues.defaultWebOrigins(settings)),
                maxFileBytes = EnvValues.long(
                    settings.get("ARCHIVE_MAX_FILE_BYTES"),
                    "ARCHIVE_MAX_FILE_BYTES",
                    UploadLimits.DEFAULT_MAX_FILE_BYTES,
                    1,
                ),
            )
        }
    }
}
