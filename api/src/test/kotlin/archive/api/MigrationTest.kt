package archive.api

import archive.api.config.DatabaseUrl
import archive.api.contract.AcceptedMime
import archive.api.contract.DerivativeState
import archive.api.contract.Folders
import archive.api.contract.Visibility
import archive.api.testing.RequiresDatabase
import archive.api.testing.TestDatabase
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import java.sql.Connection
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** db/migration on a fresh Postgres: applied once, and the schema refuses what the contract refuses. */
@ExtendWith(RequiresDatabase::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationTest {
    private lateinit var url: DatabaseUrl
    private var blobs = 0

    private fun flyway() = Flyway.configure()
        .dataSource(url.jdbcUrl, url.user, url.password)
        .locations("classpath:db/migration")
        .validateMigrationNaming(true)
        .load()

    @BeforeAll
    fun migrate() {
        url = DatabaseUrl.parse(TestDatabase.fresh())
        assertEquals(flyway().info().pending().size, flyway().migrate().migrationsExecuted)
        assertEquals(0, flyway().migrate().migrationsExecuted)
    }

    private fun <T> sql(block: (Connection) -> T): T =
        java.sql.DriverManager.getConnection(url.jdbcUrl, url.user, url.password).use(block)

    private fun execute(statement: String, vararg values: Any?) = sql { connection ->
        connection.prepareStatement(statement).use { prepared ->
            values.forEachIndexed { index, value -> prepared.setObject(index + 1, value) }
            prepared.execute()
        }
    }

    private fun insertAsset(vararg fields: Pair<String, Any?>) {
        blobs += 1
        val row = linkedMapOf<String, Any?>(
            "folder_id" to Folders.PUBLIC_ROOT_ID,
            "blob_id" to blobs.toString(16).padStart(32, '0'),
            "name" to "a.jpg",
            "kind" to "image",
            "mime" to "image/jpeg",
            "size" to 1,
            "uploader_sub" to "test:owner",
            "uploader_email" to "owner@example.com",
        )
        row.putAll(fields)
        execute(
            "insert into assets (${row.keys.joinToString()}) values (${row.keys.joinToString { "?" }})",
            *row.values.toTypedArray(),
        )
    }

    @Test
    fun `the first migration is V1 and is recorded`() {
        val versions = sql { connection ->
            connection.createStatement().executeQuery("select version from flyway_schema_history where success order by installed_rank").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
        assertEquals("1", versions.first())
    }

    @Test
    fun `seeds exactly one public root`() {
        val roots = sql { connection ->
            connection.createStatement().executeQuery("select id, name, visibility, owner_sub from folders where parent_id is null").use { rows ->
                buildList { while (rows.next()) add(listOf(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4))) }
            }
        }
        assertEquals(listOf(listOf(Folders.PUBLIC_ROOT_ID.toString(), "Public", "public", Folders.SYSTEM_SUB)), roots)
        assertFailsWith<SQLException> { execute("insert into folders (name, visibility, owner_sub) values ('Other', 'public', 'x')") }
    }

    @Test
    fun `sibling folder names are unique regardless of case`() {
        execute("insert into folders (parent_id, name, visibility, owner_sub) values (?, 'Trips', 'public', 'x')", Folders.PUBLIC_ROOT_ID)
        assertFailsWith<SQLException> {
            execute("insert into folders (parent_id, name, visibility, owner_sub) values (?, 'trips', 'public', 'y')", Folders.PUBLIC_ROOT_ID)
        }
    }

    @Test
    fun `private roots - one per owner`() {
        execute("insert into folders (name, visibility, owner_sub) values ('Mine', 'private', 'a')")
        execute("insert into folders (name, visibility, owner_sub) values ('Mine', 'private', 'b')")
        assertFailsWith<SQLException> { execute("insert into folders (name, visibility, owner_sub) values ('Again', 'private', 'a')") }
    }

    @Test
    fun `folders take exactly the contract's visibilities`() {
        for (visibility in Visibility.entries) {
            execute(
                "insert into folders (parent_id, name, visibility, owner_sub) values (?, ?, ?, 'x')",
                Folders.PUBLIC_ROOT_ID, "Tier ${visibility.wire}", visibility.wire,
            )
        }
        assertFailsWith<SQLException> {
            execute("insert into folders (parent_id, name, visibility, owner_sub) values (?, 'Odd', 'secret', 'x')", Folders.PUBLIC_ROOT_ID)
        }
    }

    @Test
    fun `the schema takes exactly the contract's formats, kinds and derivative states`() {
        for (mime in AcceptedMime.entries) {
            insertAsset("mime" to mime.wire, "kind" to mime.kind.wire)
        }
        for (state in DerivativeState.entries) {
            insertAsset("derivative" to state.wire)
        }
        for (bad in listOf("mime" to "text/html", "mime" to "image/svg+xml", "kind" to "archive", "derivative" to "maybe")) {
            assertFailsWith<SQLException>(bad.toString()) { insertAsset(bad) }
        }
    }

    @Test
    fun `blob ids must be store ids, never paths`() {
        assertFailsWith<SQLException> { insertAsset("blob_id" to "../../etc/passwd") }
        assertFailsWith<SQLException> { insertAsset("blob_id" to "A".repeat(32)) }
    }

    @Test
    fun `captured dates - month needs year, day needs month, a date needs a source`() {
        insertAsset("captured_year" to 2010, "captured_on_source" to "file")
        insertAsset("captured_year" to 2010, "captured_month" to 6, "captured_day" to 15, "captured_on_source" to "user")
        for (bad in listOf(
            arrayOf("captured_month" to 6, "captured_on_source" to "user"),
            arrayOf("captured_year" to 2010, "captured_day" to 15, "captured_on_source" to "user"),
            arrayOf("captured_year" to 2010),
            arrayOf("captured_on_source" to "user"),
            arrayOf("captured_year" to 999, "captured_on_source" to "user"),
        )) {
            assertFailsWith<SQLException>(bad.toList().toString()) { insertAsset(*bad) }
        }
    }

    @Test
    fun `a folder with assets can't be deleted`() {
        val id = java.util.UUID.randomUUID()
        execute("insert into folders (id, parent_id, name, visibility, owner_sub) values (?, ?, 'Full', 'public', 'x')", id, Folders.PUBLIC_ROOT_ID)
        insertAsset("folder_id" to id)
        assertFailsWith<SQLException> { execute("delete from folders where id = ?", id) }
    }
}
