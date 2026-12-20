package archive.store.disk

import archive.store.contract.BlobIds
import archive.store.contract.ErrorCode
import archive.store.http.StoreException
import java.nio.file.Path

object UploadIds {
    private val PATTERN = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

    /** An upload id (a UUID, any case) in lower case, or null when it isn't one. */
    fun parse(value: String?): String? = value?.lowercase()?.takeIf(PATTERN::matches)
}

/** The files of one blob: the uploaded bytes, the playable copy, the poster, and what the store knows about it. */
enum class BlobFile(val fileName: String) {
    ORIGINAL("original"),
    DISPLAY("display"),
    POSTER("poster"),
    INFO("info.json"),
    ;

    companion object {
        val RENDITIONS = listOf(ORIGINAL, DISPLAY, POSTER)
    }
}

/**
 * Every path the store touches. Each one is built from the data dir and a
 * checked id (never a name or anything else from a request), then checked
 * again to stay inside the data dir.
 */
class StorePaths(dataDir: Path) {
    val root: Path = dataDir.toAbsolutePath().normalize()

    private fun inside(vararg parts: String): Path = checked(parts.fold(root) { path, part -> path.resolve(part) })

    private fun checked(path: Path): Path {
        val full = path.normalize()
        if (full == root || !full.startsWith(root)) {
            throw internal()
        }
        return full
    }

    fun marker(): Path = inside(DataDir.MARKER_FILE)

    fun transcoderSeen(): Path = inside("transcoder.json")

    fun blobsDir(): Path = inside("blobs")

    fun uploadsDir(): Path = inside("uploads")

    fun tmpDir(): Path = inside("tmp")

    fun trashDir(): Path = inside("trash")

    fun blobDir(blobId: String): Path {
        if (!BlobIds.isValid(blobId)) {
            throw StoreException.notFound("No such blob.")
        }
        return inside("blobs", blobId.substring(0, 2), blobId)
    }

    fun blobFile(blobId: String, file: BlobFile): Path = checked(blobDir(blobId).resolve(file.fileName))

    fun uploadDir(uploadId: String): Path {
        if (UploadIds.parse(uploadId) != uploadId) {
            throw StoreException.notFound("No such upload.")
        }
        return inside("uploads", uploadId)
    }

    fun uploadData(uploadId: String): Path = checked(uploadDir(uploadId).resolve("data"))

    fun uploadRecord(uploadId: String): Path = checked(uploadDir(uploadId).resolve("upload.json"))

    /** A fresh name under tmp/; the random part is made by the store, never taken from a request. */
    fun tmpFile(random: String, extension: String = ""): Path {
        if (!RANDOM.matches(random) || !EXTENSION.matches(extension)) {
            throw internal()
        }
        return inside("tmp", random + extension)
    }

    fun trashEntry(random: String): Path {
        if (!RANDOM.matches(random)) {
            throw internal()
        }
        return inside("trash", random)
    }

    override fun toString() = "StorePaths"

    private companion object {
        val RANDOM = Regex("^[0-9a-f]{16,64}$")
        val EXTENSION = Regex("^(\\.[a-z0-9]{1,5})?$")

        fun internal() = StoreException(500, ErrorCode.INTERNAL, "Something went wrong.")
    }
}
