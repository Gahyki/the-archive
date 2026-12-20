package archive.api.assets

import archive.api.contract.AssetOrder
import archive.api.contract.PartialDate
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Paging in the one order, against rows in memory; ListingDbTest does the same against Postgres. */
class ListingTest {
    private data class Row(val id: String, val name: String, val uploadedAt: Instant, val capturedOn: PartialDate?) : AssetOrder.Sortable {
        override val sortId get() = id
        override val sortName get() = name
        override val sortUploadedAtMillis get() = uploadedAt.toEpochMilli()
        override val sortCapturedOn get() = capturedOn
    }

    private val dates = listOf(
        null,
        PartialDate(2010),
        PartialDate(2010, 6),
        PartialDate(2010, 6, 15),
        PartialDate(2010, 6, 2),
        PartialDate(2011, 1, 2),
        PartialDate(2009),
    )
    private val times = listOf("2026-01-01T00:00:00.000Z", "2026-01-01T00:00:00.001Z", "2025-05-05T10:00:00.000Z").map(Instant::parse)
    private val names = listOf("a.jpg", "A.jpg", "IMG_2.jpg", "img_10.jpg", "b.pdf", "Ä.jpg")

    private fun rows(random: Random, count: Int) = List(count) {
        Row(UUID(random.nextLong(), random.nextLong()).toString(), names.random(random), times.random(random), dates.random(random))
    }

    /** Rows in key order, but rows whose keys tie come shuffled, as Postgres may give them. */
    private fun <T : AssetOrder.Sortable> memory(rows: List<T>, random: Random) = object : ListingSource<T> {
        private fun keyOrder(list: List<T>) = list.map { it to random.nextDouble() }
            .sortedWith { a, b -> compareOrderKeys(a.first, b.first).takeIf { it != 0 } ?: a.second.compareTo(b.second) }
            .map { it.first }

        override fun after(key: OrderKey?, limit: Int) = keyOrder(rows.filter { key == null || compareOrderKeys(it, key) > 0 }).take(limit)

        override fun tied(key: OrderKey) = keyOrder(rows.filter { compareOrderKeys(it, key) == 0 })
    }

    private fun <T : AssetOrder.Sortable> allPages(source: ListingSource<T>, limit: Int): List<List<T>> {
        val pages = mutableListOf<List<T>>()
        var cursor: AssetOrder.Sortable? = null
        while (true) {
            val page = listPage(source, cursor, limit)
            pages += page.items
            val next = page.next ?: return pages
            cursor = assertNotNull(Cursor.decode(Cursor.encode(next)))
        }
    }

    @Test
    fun `pages put together are exactly the one order, even with many ties`() {
        for (seed in 1..150) {
            val random = Random(seed)
            val rows = rows(random, random.nextInt(40))
            val limit = 1 + random.nextInt(7)
            val pages = allPages(memory(rows, random), limit)
            assertEquals(rows.sortedWith(AssetOrder.COMPARATOR).map { it.id }, pages.flatten().map { it.id }, "seed $seed, limit $limit")
            for (page in pages.dropLast(1)) {
                assertEquals(limit, page.size, "seed $seed: only the last page may be short")
            }
        }
    }

    @Test
    fun `an empty folder is one empty page`() {
        assertEquals(Page<Row>(emptyList(), null), listPage(memory(emptyList<Row>(), Random(1)), null, 10))
    }

    @Test
    fun `a cursor still works after its asset is deleted`() {
        val random = Random(7)
        val rows = rows(random, 30)
        val sorted = rows.sortedWith(AssetOrder.COMPARATOR)
        val first = listPage(memory(rows, random), null, 10)
        val next = assertNotNull(first.next)
        val second = listPage(memory(rows.filter { it.id != next.id }, random), next, 10)
        assertEquals(sorted.subList(10, 20).map { it.id }, second.items.map { it.id })
    }

    @Test
    fun `the key order never contradicts the one order`() {
        val rows = rows(Random(3), 60)
        for (a in rows) {
            for (b in rows) {
                if (AssetOrder.COMPARATOR.compare(a, b) < 0) {
                    assertTrue(compareOrderKeys(a, b) <= 0, "$a before $b")
                }
            }
        }
    }

    @Test
    fun `cursors round-trip, and anything else is refused`() {
        val position = CursorPosition("00000000-0000-4000-8000-000000000123", "Ä trip/../x 2010.jpg", Instant.parse("2026-01-01T00:00:00.001Z"), PartialDate(2010, 6))
        assertEquals(position, Cursor.decode(Cursor.encode(position)))
        val undated = position.copy(capturedOn = null, uploadedAt = Instant.parse("2026-01-01T00:00:00Z"))
        assertEquals(undated, Cursor.decode(Cursor.encode(undated)))
        for (edge in listOf("0001-01-01T00:00:00Z", "9999-12-31T23:59:59.999Z")) {
            val atEdge = position.copy(uploadedAt = Instant.parse(edge))
            assertEquals(atEdge, Cursor.decode(Cursor.encode(atEdge)), edge)
        }
        fun encode(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
        val u = "2026-01-01T00:00:00.001Z"
        val id = position.id
        for (bad in listOf(
            "",
            "not base64 !",
            encode("""{"i":"x","n":"a","u":"$u","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"yesterday","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"+1000000000-01-01T00:00:00Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"-1000000000-01-01T00:00:00Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"+300000-01-01T00:00:00Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"+10000-01-01T00:00:00Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"9999-12-31T23:00:00-05:00","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"0000-12-31T23:59:59.999Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"-5000-01-01T00:00:00Z","c":null}"""),
            encode("""{"i":"$id","n":"a","u":"$u","c":{"year":2010,"day":3}}"""),
            encode("""{"i":"$id","n":"a","u":"$u","c":{"year":2011,"month":2,"day":29}}"""),
            encode("""{"i":"$id","n":"a","u":"$u","c":{"year":"2010"}}"""),
            encode("""{"i":"$id","n":"a","u":"$u","c":{"year":2010,"hour":3}}"""),
            encode("""{"i":"$id","n":"a","u":"$u","c":null,"extra":1}"""),
            encode("""{"i":"$id","n":"a","u":"$u"}"""),
            encode("""{"i":"$id","n":"a","n":"b","u":"$u","c":null}"""),
            encode("""{"i":"$id","n":"${"x".repeat(256)}","u":"$u","c":null}"""),
            encode("""{"i":"$id","n":5,"u":"$u","c":null}"""),
            encode("[1,2]"),
        )) {
            assertNull(Cursor.decode(bad), bad)
        }
    }
}
