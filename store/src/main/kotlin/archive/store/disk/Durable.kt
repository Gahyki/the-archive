package archive.store.disk

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.LinkOption
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.HexFormat

/** Flushes to the disk. One seam, so tests can see what was flushed and in what order. */
interface Syncs {
    /** A file's bytes. */
    fun file(path: Path)

    /** A folder's entries: a file renamed or made in it lasts through a power cut. */
    fun dir(path: Path)

    object Disk : Syncs {
        override fun file(path: Path) = FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }

        override fun dir(path: Path) = FileChannel.open(path, StandardOpenOption.READ).use { it.force(true) }
    }
}

/** File work every part of the store shares. Folders are 0700 and files 0600 where the disk has POSIX modes. */
object Durable {
    private val random = SecureRandom()
    private val ownerOnlyDir = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    private val ownerOnlyFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

    /** 128 random bits as hex: blob ids and tmp/trash names. */
    fun randomName(): String = HexFormat.of().formatHex(ByteArray(16).also(random::nextBytes))

    /**
     * Writes bytes under tmp/, flushes them, renames the file into place and
     * flushes the folder, so readers never see half a file and a power cut
     * never leaves an empty one.
     */
    fun writeAtomic(paths: StorePaths, syncs: Syncs, target: Path, bytes: ByteArray) {
        val temporary = paths.tmpFile(randomName(), ".json")
        try {
            createFile(temporary)
            Files.write(temporary, bytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
            syncs.file(temporary)
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            Files.deleteIfExists(temporary)
            throw error
        }
        syncs.dir(target.parent)
    }

    /** A new empty file; fails if it is there. */
    fun createFile(path: Path) {
        try {
            Files.createFile(path, ownerOnlyFile)
        } catch (_: UnsupportedOperationException) {
            Files.createFile(path)
        }
    }

    /** One level, never its parents, so a data dir that went away stays away. An existing folder is fine. */
    fun makeDir(path: Path) {
        try {
            createDir(path)
        } catch (_: FileAlreadyExistsException) {
            if (!Files.isDirectory(path)) {
                throw FileAlreadyExistsException(path.fileName.toString())
            }
        }
    }

    /** A new folder; fails if it is there. */
    fun createDir(path: Path) {
        try {
            Files.createDirectory(path, ownerOnlyDir)
        } catch (_: UnsupportedOperationException) {
            Files.createDirectory(path)
        }
    }

    /** Up to length bytes at position; fewer at the end of the file. */
    fun readAt(channel: FileChannel, position: Long, length: Int): ByteArray {
        val left = channel.size() - position
        if (position < 0 || left <= 0 || length <= 0) {
            return ByteArray(0)
        }
        val buffer = ByteBuffer.allocate(minOf(length.toLong(), left).toInt())
        var at = position
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer, at)
            if (read <= 0) {
                break
            }
            at += read
        }
        return buffer.array().copyOf(buffer.position())
    }

    fun sizeOf(path: Path): Long? = try {
        Files.size(path)
    } catch (_: NoSuchFileException) {
        null
    }

    fun list(dir: Path): List<Path> = try {
        Files.list(dir).use { it.toList() }
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    fun deleteTree(path: Path) {
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            list(path).forEach(::deleteTree)
        }
        Files.deleteIfExists(path)
    }
}
