package archive.grant

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import kotlin.system.exitProcess

/**
 * A new Ed25519 pair for grants as .env lines, one line per key with literal
 * \n: the private key for the api, the public key for the store. The .env is
 * read the way scripts/dev-lib.sh reads it: one KEY=VALUE per line.
 */
object GrantKeyFile {
    private val NAMES = setOf(Grants.PRIVATE_KEY_ENV, Grants.PUBLIC_KEY_ENV)
    private const val USAGE = "usage: scripts/grant-keys.sh [--write | --shell]"

    fun lines(pair: KeyPair, shell: Boolean = false): List<String> =
        listOf(Grants.PRIVATE_KEY_ENV to GrantKeys.privateKeyPem(pair.private), Grants.PUBLIC_KEY_ENV to GrantKeys.publicKeyPem(pair.public))
            .map { (name, pem) ->
                val oneLine = pem.trim().replace("\n", "\\n")
                if (shell) "export $name='$oneLine'" else "$name=\"$oneLine\""
            }

    /**
     * Writes the pair into the .env at [file], replacing every old entry of
     * either key and keeping every other line and the file's line endings.
     * The result is a new mode-600 file moved over the old one, so the key
     * never sits in a file others can read. A symlinked .env is written where
     * it points.
     */
    fun write(file: Path, pair: KeyPair) {
        val target = if (Files.exists(file)) file.toRealPath() else file.toAbsolutePath()
        val text = if (Files.exists(target)) Files.readString(target) else ""
        val eol = if ("\r\n" in text) "\r\n" else "\n"
        val kept = withoutKeys(text.split(Regex("\r?\n"))).dropLastWhile { it.isEmpty() }
        val content = (kept + lines(pair) + "").joinToString(eol)
        val temporary = target.resolveSibling("${target.fileName}.${ProcessHandle.current().pid()}.tmp")
        try {
            createPrivateFile(temporary)
            Files.writeString(temporary, content)
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (error: Exception) {
            Files.deleteIfExists(temporary)
            throw error
        }
    }

    /** The lines without the ones scripts/dev-lib.sh reads as either key: those whose text before the first = is the key's name. */
    fun withoutKeys(lines: List<String>): List<String> = lines.filterNot { it.substringBefore('=', "") in NAMES }

    /** scripts/grant-keys.sh: prints .env lines; --shell prints export lines; --write puts them in [dir]/.env (mode 600). */
    fun run(args: List<String>, dir: Path, out: (String) -> Unit, err: (String) -> Unit): Int {
        if (args.any { it != "--write" && it != "--shell" }) {
            err(USAGE)
            return 2
        }
        val pair = GrantKeys.generate()
        if ("--write" in args) {
            write(dir.resolve(".env"), pair)
            out("Wrote ${Grants.PRIVATE_KEY_ENV} and ${Grants.PUBLIC_KEY_ENV} to .env (mode 600).")
        } else {
            lines(pair, shell = "--shell" in args).forEach(out)
        }
        return 0
    }

    private fun createPrivateFile(path: Path) {
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (_: UnsupportedOperationException) {
            Files.createFile(path)
        }
    }
}

/** The grantKeys Gradle task runs this in the repo's root. */
fun main(args: Array<String>) {
    val status = GrantKeyFile.run(args.toList(), Path.of(""), ::println, System.err::println)
    if (status != 0) {
        exitProcess(status)
    }
}
