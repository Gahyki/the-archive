package archive.api.assets

import archive.api.config.DatabaseUrl
import archive.api.contract.AssetOrder
import archive.api.contract.Folders
import archive.api.contract.PartialDate
import archive.api.db.forDb
import archive.api.testing.newBlobId
import archive.api.testing.RequiresDatabase
import archive.api.testing.TestDatabase
import archive.api.testing.TestJson
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The listing order in Postgres: every page size gives exactly AssetOrder, from the index. */
@ExtendWith(RequiresDatabase::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ListingDbTest {
    private lateinit var jdbc: JdbcClient
    private lateinit var folderId: UUID
    private val rows = mutableListOf<CursorPosition>()

    private val dates = listOf(
        null,
        PartialDate(2010),
        PartialDate(2010, 6),
        PartialDate(2010, 6, 15),
        PartialDate(2010, 12, 2),
        PartialDate(2011),
        PartialDate(1999, 1, 31),
    )
    private val times = listOf("2026-01-01T00:00:00.000Z", "2026-01-01T00:00:00.001Z", "2024-02-29T23:59:59.999Z").map(Instant::parse)
    private val names = listOf("a.jpg", "A.jpg", "IMG_2.jpg", "img_10.jpg", "IMG_1.jpg", "b.pdf", "é.jpg", "e.jpg")

    private fun insertFolder(name: String): UUID =
        jdbc.sql("insert into folders (parent_id, name, visibility, owner_sub) values (:parent, :name, 'public', 'test:owner') returning id")
            .param("parent", Folders.PUBLIC_ROOT_ID)
            .param("name", name)
            .query(UUID::class.java)
            .single()

    @BeforeAll
    fun seed() {
        val database = TestDatabase.fresh()
        val url = DatabaseUrl.parse(database)
        Flyway.configure().dataSource(url.jdbcUrl, url.user, url.password).locations("classpath:db/migration").load().migrate()
        jdbc = JdbcClient.create(SingleConnectionDataSource(TestDatabase.connect(database), true))
        folderId = insertFolder("Order")
        val other = insertFolder("Other")
        var n = 0
        for (capturedOn in dates) {
            for (uploadedAt in times) {
                for (name in names.take(1 + n % names.size)) {
                    n += 1
                    val id = jdbc.sql(
                        """
                        insert into assets (folder_id, blob_id, name, kind, mime, size, uploaded_at, uploader_sub, uploader_email,
                                            captured_year, captured_month, captured_day, captured_on_source)
                        values (:folder, :blob, :name, 'image', 'image/jpeg', 1, :uploadedAt, 'test:owner', 'owner@example.com',
                                :year, :month, :day, :source)
                        returning id
                        """,
                    )
                        .param("folder", if (n % 5 == 0) other else folderId)
                        .param("blob", newBlobId())
                        .param("name", name)
                        .param("uploadedAt", uploadedAt.forDb())
                        .param("year", capturedOn?.year)
                        .param("month", capturedOn?.month)
                        .param("day", capturedOn?.day)
                        .param("source", capturedOn?.let { "file" })
                        .query(UUID::class.java)
                        .single()
                    if (n % 5 != 0) {
                        rows += CursorPosition(id.toString(), name, uploadedAt, capturedOn)
                    }
                }
            }
        }
    }

    @Test
    fun `every page size gives exactly the one order, and only this folder's assets`() {
        val expected = rows.sortedWith(AssetOrder.COMPARATOR).map { it.id }
        for (limit in listOf(1, 2, 3, 5, 8, 13, 50, 500)) {
            val seen = mutableListOf<String>()
            var cursor: AssetOrder.Sortable? = null
            while (true) {
                val page = listPage(FolderListing(jdbc, folderId), cursor, limit)
                seen += page.items.map { it.id.toString() }
                cursor = page.next ?: break
            }
            assertEquals(expected, seen, "limit $limit")
        }
    }

    @Test
    fun `upload times keep milliseconds only, as AssetOrder compares them`() {
        val stored = jdbc.sql(
            """
            insert into assets (folder_id, blob_id, name, kind, mime, size, uploaded_at, uploader_sub, uploader_email)
            values (:folder, :blob, 'micro.jpg', 'image', 'image/jpeg', 1, '2026-03-03T10:00:00.123456Z', 's', 'e@example.com')
            returning uploaded_at
            """,
        )
            .param("folder", insertFolder("Micro"))
            .param("blob", newBlobId())
            .query(OffsetDateTime::class.java)
            .single()
        assertEquals(Instant.parse("2026-03-03T10:00:00.123Z"), stored.toInstant())
    }

    @Test
    fun `the paged queries are served in index order, with no sort`() {
        val listing = FolderListing(jdbc, folderId)
        val key = OrderKey.of(rows.first())
        val after = listing.bind(jdbc.sql(EXPLAIN + listing.afterSql(key)), key, 6)
        val first = listing.bind(jdbc.sql(EXPLAIN + listing.afterSql(null)), null, 6)
        val tied = listing.bind(jdbc.sql(EXPLAIN + FolderListing.TIED_SQL), key, null)
        jdbc.sql("set enable_seqscan = off").update()
        try {
            for ((name, statement) in listOf("after" to after, "first" to first, "tied" to tied)) {
                val nodes = planNodes(statement)
                val scan = nodes.singleOrNull { it.path("Index Name").asString() == "assets_folder_order" }
                assertNotNull(scan, "$name: $nodes")
                if (name != "tied") {
                    assertTrue(nodes.none { "Sort" in it.path("Node Type").asString() }, "$name sorts: $nodes")
                }
                if (name == "after") {
                    assertTrue("ROW(" in scan.path("Index Cond").asString(), "the key comparison is part of the index scan: $nodes")
                }
            }
        } finally {
            jdbc.sql("set enable_seqscan = on").update()
        }
    }

    /** Every node of the plan Postgres gives for statement. */
    private fun planNodes(statement: JdbcClient.StatementSpec): List<JsonNode> {
        val plan = TestJson.mapper.readTree(statement.query(String::class.java).single()).path(0).path("Plan")
        return generateSequence(listOf(plan)) { level -> level.flatMap { it.path("Plans").values() }.ifEmpty { null } }.flatten().toList()
    }

    private companion object {
        const val EXPLAIN = "explain (format json) "
    }
}
