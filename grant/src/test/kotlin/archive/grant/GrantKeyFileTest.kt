package archive.grant

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GrantKeyFileTest {
    @TempDir
    lateinit var dir: Path

    // Key headers are put together here so this file holds no whole one.
    private val privateBegin = "-----BEGIN PRIVATE" + " KEY-----"
    private val privateEnd = "-----END PRIVATE" + " KEY-----"

    /** Entries as scripts/dev-lib.sh reads them: the text before the first = names the key, one line each. */
    private val oldLines = listOf(
        "# Archive settings",
        "DATABASE_URL=postgres://postgres:fake-secret@127.0.0.1:5432/postgres",
        "ARCHIVE_GRANT_PRIVATE_KEY=\"OLD-ONE-LINE\"",
        "ARCHIVE_GRANT_PUBLIC_KEY='OLD-SINGLE'",
        "ARCHIVE_GRANT_PUBLIC_KEY=OLD-UNQUOTED",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
        "",
        "# a note that stays",
        "NOTE=\"first line",
        "ARCHIVE_GRANT_PUBLIC_KEY=\"OLD-INSIDE-A-QUOTE-OF-ANOTHER-LINE",
        "last line\"",
        "ARCHIVE_GRANT_PRIVATE_KEY_NOTE=another name, so it stays",
        "export ARCHIVE_GRANT_PRIVATE_KEY=stays: dev-lib skips this line as not KEY=VALUE",
        " ARCHIVE_GRANT_PUBLIC_KEY=stays: dev-lib skips this line too",
        "ARCHIVE_DEV_ACCOUNT=owner@example.com:owner",
        "AFTER=1",
        "",
    )
    private val keptLines = listOf(
        "# Archive settings",
        "DATABASE_URL=postgres://postgres:fake-secret@127.0.0.1:5432/postgres",
        "",
        "# a note that stays",
        "NOTE=\"first line",
        "last line\"",
        "ARCHIVE_GRANT_PRIVATE_KEY_NOTE=another name, so it stays",
        "export ARCHIVE_GRANT_PRIVATE_KEY=stays: dev-lib skips this line as not KEY=VALUE",
        " ARCHIVE_GRANT_PUBLIC_KEY=stays: dev-lib skips this line too",
        "ARCHIVE_DEV_ACCOUNT=owner@example.com:owner",
        "AFTER=1",
    )

    private fun mode(file: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(file))

    private fun fileKey(file: Path): Any? = Files.readAttributes(file, BasicFileAttributes::class.java).fileKey()

    /** The two key lines' values, checked to be a working pair. */
    private fun assertWorkingPair(lines: List<String>): Pair<String, String> {
        val private = Regex("^ARCHIVE_GRANT_PRIVATE_KEY=\"(.*)\"$").matchEntire(lines.single { it.startsWith("ARCHIVE_GRANT_PRIVATE_KEY=\"-") })!!
        val public = Regex("^ARCHIVE_GRANT_PUBLIC_KEY=\"(.*)\"$").matchEntire(lines.single { it.startsWith("ARCHIVE_GRANT_PUBLIC_KEY=") })!!
        val privateKey = GrantKeys.privateKey(Grants.pemFromEnv(private.groupValues[1])!!)
        val publicKey = GrantKeys.publicKey(Grants.pemFromEnv(public.groupValues[1])!!)
        val token = GrantJws.sign(GrantFixtures.claims(GrantAction.VIEW), privateKey)
        assertEquals(GrantAction.VIEW, GrantJws.open(token, publicKey).action)
        return private.groupValues[1] to public.groupValues[1]
    }

    private class Ran(val status: Int, val out: List<String>, val err: List<String>)

    private fun run(vararg args: String): Ran {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        return Ran(GrantKeyFile.run(args.toList(), dir, { out += it }, { err += it }), out, err)
    }

    @Test
    fun `replaces every old key entry, keeps every other line and the line endings, and leaves the file mode 600`() {
        val file = dir.resolve(".env")
        Files.writeString(file, oldLines.joinToString("\r\n"))
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        val before = fileKey(file)

        GrantKeyFile.write(file, GrantKeys.generate())

        assertEquals("rw-------", mode(file))
        assertNotEquals(before, fileKey(file), "the new key must go into a new file, not the old 644 one")
        val text = Files.readString(file)
        assertFalse("OLD-" in text)
        assertFalse(Regex("[^\r]\n").containsMatchIn(text), "line endings stay CRLF")
        val lines = text.split("\r\n")
        assertEquals(keptLines, lines.take(keptLines.size))
        val added = lines.drop(keptLines.size)
        assertEquals(3, added.size)
        assertTrue(Regex("^ARCHIVE_GRANT_PRIVATE_KEY=\"${Regex.escape(privateBegin)}\\\\n.*\\\\n${Regex.escape(privateEnd)}\"$").matches(added[0]))
        assertTrue(Regex("^ARCHIVE_GRANT_PUBLIC_KEY=\"-----BEGIN PUBLIC KEY-----\\\\n.*\\\\n-----END PUBLIC KEY-----\"$").matches(added[1]))
        assertEquals("", added[2])
        assertWorkingPair(added)
        assertEquals(emptyList(), Files.list(dir).map { it.fileName.toString() }.filter { it != ".env" }.toList())
    }

    @Test
    fun `an unclosed quote is one line, as dev-lib reads it, so the lines after it stay`() {
        val lines = listOf(
            "ARCHIVE_GRANT_PUBLIC_KEY=\"TYPO-UNCLOSED",
            "DATABASE_URL=postgres://postgres:fake-secret@127.0.0.1:5432/postgres",
            "ARCHIVE_DEV_ACCOUNT=owner@example.com:owner",
            "NOTE=\"hi\"",
            "AFTER=1",
        )
        assertEquals(lines.drop(1), GrantKeyFile.withoutKeys(lines))
    }

    @Test
    fun `creates a mode-600 env file when there is none, and a second run replaces the first pair`() {
        val file = dir.resolve(".env")
        GrantKeyFile.write(file, GrantKeys.generate())
        assertEquals("rw-------", mode(file))
        val first = assertWorkingPair(Files.readAllLines(file))

        GrantKeyFile.write(file, GrantKeys.generate())
        val lines = Files.readAllLines(file)
        val second = assertWorkingPair(lines)
        assertNotEquals(first, second)
        assertEquals(2, lines.count { it.isNotBlank() })
    }

    @Test
    fun `a symlinked env file is written where it points, and stays a link`() {
        val real = dir.resolve("real.env")
        Files.writeString(real, "AFTER=1\n")
        val link = Files.createSymbolicLink(dir.resolve(".env"), real.fileName)
        GrantKeyFile.write(link, GrantKeys.generate())
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("AFTER=1", Files.readAllLines(real).first())
        assertWorkingPair(Files.readAllLines(real))
    }

    @Test
    fun `printed lines are env lines or shell exports, one line per key`() {
        val pair = GrantKeys.generate()
        val env = GrantKeyFile.lines(pair)
        assertEquals(2, env.size)
        assertWorkingPair(env)
        val shell = GrantKeyFile.lines(pair, shell = true)
        assertTrue(shell[0].startsWith("export ARCHIVE_GRANT_PRIVATE_KEY='") && shell[0].endsWith("'"))
        assertTrue(shell[1].startsWith("export ARCHIVE_GRANT_PUBLIC_KEY='") && shell[1].endsWith("'"))
        assertTrue(shell.none { '\n' in it })
    }

    @Test
    fun `the script prints env lines, or shell exports, and writes nothing`() {
        val printed = run()
        assertEquals(0, printed.status)
        assertWorkingPair(printed.out)
        assertEquals(emptyList(), printed.err)
        val shell = run("--shell")
        assertEquals(0, shell.status)
        assertTrue(shell.out.size == 2 && shell.out.all { it.startsWith("export ARCHIVE_GRANT_") }, shell.out.toString())
        assertFalse(Files.exists(dir.resolve(".env")))
    }

    @Test
    fun `the script's --write puts the pair in the directory's env file and prints no key`() {
        val wrote = run("--write")
        assertEquals(0, wrote.status)
        assertEquals(listOf("Wrote ARCHIVE_GRANT_PRIVATE_KEY and ARCHIVE_GRANT_PUBLIC_KEY to .env (mode 600)."), wrote.out)
        val file = dir.resolve(".env")
        assertEquals("rw-------", mode(file))
        assertWorkingPair(Files.readAllLines(file))
    }

    @Test
    fun `any other argument prints the usage, exits 2 and touches nothing`() {
        for (args in listOf(arrayOf("--bogus"), arrayOf("--write", "--bogus"), arrayOf("write"))) {
            val refused = run(*args)
            assertEquals(2, refused.status, args.toList().toString())
            assertEquals(listOf("usage: scripts/grant-keys.sh [--write | --shell]"), refused.err)
            assertEquals(emptyList(), refused.out)
        }
        assertFalse(Files.exists(dir.resolve(".env")))
    }
}
