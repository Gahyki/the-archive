package archive.store.disk

import archive.store.disk.Records.valueOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant

/** The data dir isn't one the store may use. The message names the folder, so it goes only to the local console or log. */
class DataDirException(message: String) : RuntimeException(message)

/**
 * The store's folder. It must hold the marker file init writes, so an
 * unmounted disk (an empty mount folder, or none) never turns into a fresh
 * store on the system drive.
 */
object DataDir {
    const val MARKER_FILE = ".archive-store"

    /** Left by a fresh disk; they don't make a folder "in use". */
    private val IGNORED_ENTRIES = setOf("lost+found", "System Volume Information", "\$RECYCLE.BIN")

    enum class Init { CREATED, ALREADY }

    private fun makeLayout(paths: StorePaths) {
        for (dir in listOf(paths.blobsDir(), paths.uploadsDir(), paths.tmpDir(), paths.trashDir())) {
            Durable.makeDir(dir)
        }
    }

    /**
     * Makes dir a store folder: the layout and a marker file. A folder that
     * already has files and no marker is refused, so the store never fills a
     * folder something else uses.
     */
    fun init(dir: Path, clock: Clock = Clock.systemUTC(), syncs: Syncs = Syncs.Disk): Init {
        val paths = StorePaths(dir)
        val existed = Files.isDirectory(paths.root)
        if (existed) {
            if (Records.readMarker(paths.marker()).valueOrNull() != null) {
                makeLayout(paths)
                return Init.ALREADY
            }
            val entries = Durable.list(paths.root).map { it.fileName.toString() }.filter { it !in IGNORED_ENTRIES }
            if (entries.isNotEmpty()) {
                throw DataDirException("${paths.root} has files and isn't an Archive store; pick an empty folder.")
            }
        } else {
            Files.createDirectories(paths.root.parent)
            Durable.createDir(paths.root)
        }
        makeLayout(paths)
        Durable.createFile(paths.marker())
        Files.write(paths.marker(), Records.bytes(Marker(1, Instant.now(clock).toString())), StandardOpenOption.WRITE)
        syncs.file(paths.marker())
        syncs.dir(paths.root)
        if (!existed) {
            syncs.dir(paths.root.parent)
        }
        return Init.CREATED
    }

    /**
     * Checks dir is a store folder before serving, and makes any layout
     * folder that is missing. A folder that doesn't exist is created only
     * when createIfMissing; an existing one without the marker is refused:
     * that is what an unmounted disk's mount folder looks like.
     */
    fun open(dir: Path, createIfMissing: Boolean): StorePaths {
        val paths = StorePaths(dir)
        if (!Files.isDirectory(paths.root) && createIfMissing) {
            init(paths.root)
            return paths
        }
        check(dir)
        makeLayout(paths)
        return paths
    }

    /** The same checks as open, writing nothing (for info). */
    fun check(dir: Path): StorePaths {
        val paths = StorePaths(dir)
        if (!Files.isDirectory(paths.root)) {
            throw DataDirException("${paths.root} doesn't exist. Make it a store first: java -jar archive-store.jar init")
        }
        if (Records.readMarker(paths.marker()).valueOrNull() == null) {
            throw DataDirException(
                "${paths.root} isn't an Archive store (no $MARKER_FILE file). If the disk isn't mounted, mount it; " +
                    "for a new empty folder run: java -jar archive-store.jar init",
            )
        }
        return paths
    }
}
