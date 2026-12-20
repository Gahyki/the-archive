package archive.store

import archive.store.config.Settings
import archive.store.config.StoreConfig
import archive.store.disk.DataDir
import archive.store.disk.DataDirException
import archive.store.disk.Durable
import archive.store.disk.Records
import archive.store.disk.Records.valueOrNull
import archive.store.disk.Syncs
import archive.store.service.BlobFiles
import archive.store.service.Bytes
import java.io.PrintStream

/**
 * The store's commands besides serve. The folder is ARCHIVE_STORE_DATA_DIR,
 * from env like every other setting, never an argument.
 */
object StoreCli {
    const val USAGE = """Usage: java -jar archive-store.jar [serve | init | info]

  serve   Run the store (the default). HOST, ARCHIVE_STORE_PORT, ARCHIVE_STORE_DATA_DIR,
          ARCHIVE_GRANT_PUBLIC_KEY, ARCHIVE_STORE_MAX_FILE_BYTES, ARCHIVE_STORE_QUOTA_BYTES,
          ARCHIVE_WEB_ORIGINS and FFMPEG_PATH come from env.
  init    Make ARCHIVE_STORE_DATA_DIR an Archive store: an empty folder, or a new path.
          Do this once, on the disk the store should use.
  info    Show what the store holds and how much room is left. Changes nothing.
"""

    fun run(args: List<String>, env: Settings, out: PrintStream, err: PrintStream): Int {
        val command = args.singleOrNull()
        if (command == null || command == "help" || command == "--help") {
            out.print(USAGE)
            return if (command == null) 2 else 0
        }
        return try {
            val config = StoreConfig.from(env)
            when (command) {
                "init" -> {
                    val result = DataDir.init(config.dataDir)
                    val created = result == DataDir.Init.CREATED
                    out.println(if (created) "Made the data dir an Archive store." else "The data dir is already an Archive store.")
                    0
                }
                "info" -> {
                    info(config, out)
                    0
                }
                else -> {
                    out.print(USAGE)
                    2
                }
            }
        } catch (error: DataDirException) {
            err.println(error.message)
            1
        } catch (error: IllegalArgumentException) {
            err.println(error.message)
            1
        }
    }

    private fun info(config: StoreConfig, out: PrintStream) {
        val paths = DataDir.check(config.dataDir)
        val files = BlobFiles(paths, Syncs.Disk)
        val states = sortedMapOf<String, Int>()
        var blobs = 0
        var bytes = 0L
        var unreadable = 0
        for (blobId in files.ids()) {
            bytes += files.sizes(blobId).values.sumOf { it ?: 0L }
            val stored = files.read(blobId)
            if (stored == null) {
                unreadable += 1
                continue
            }
            blobs += 1
            states.merge(stored.derivative.wire, 1, Int::plus)
        }
        val uploads = sortedMapOf<String, Int>()
        for (dir in Durable.list(paths.uploadsDir())) {
            val record = Records.readUpload(dir.resolve("upload.json")).valueOrNull()
            uploads.merge(record?.state?.wire ?: "unreadable", 1, Int::plus)
        }
        fun counts(map: Map<String, Int>) = map.entries.joinToString(", ") { "${it.key} ${it.value}" }.ifEmpty { "none" }
        out.println("Files: $blobs (${Bytes.format(bytes)} with playable copies and posters)")
        out.println("Playable copies: ${counts(states)}")
        out.println("Uploads: ${counts(uploads)}")
        out.println("Disk free: ${Bytes.format(paths.root.toFile().usableSpace)}")
        if (unreadable > 0) {
            out.println("Needs a look: $unreadable blob folder(s) without a readable info.json.")
        }
    }
}
