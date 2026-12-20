package archive.api.assets

import archive.api.contract.AssetOrder
import archive.api.contract.PartialDate
import archive.api.db.forDb
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** What decides the order before names and ids do: capturedOn, then the upload time. */
data class OrderKey(val capturedOn: PartialDate?, val uploadedAtMillis: Long) : AssetOrder.Sortable {
    override val sortId get() = ""
    override val sortName get() = ""
    override val sortUploadedAtMillis get() = uploadedAtMillis
    override val sortCapturedOn get() = capturedOn

    companion object {
        fun of(item: AssetOrder.Sortable) = OrderKey(item.sortCapturedOn, item.sortUploadedAtMillis)
    }
}

/** AssetOrder with the name and id ties left out. */
fun compareOrderKeys(a: AssetOrder.Sortable, b: AssetOrder.Sortable): Int =
    AssetOrder.COMPARATOR.compare(OrderKey.of(a), OrderKey.of(b))

/**
 * Where the rows come from. Both return rows in compareOrderKeys order, in
 * any order among equal keys. after: keys strictly after key (from the start
 * when null), at most limit. tied: every row whose key equals key.
 */
interface ListingSource<T : AssetOrder.Sortable> {
    fun after(key: OrderKey?, limit: Int): List<T>

    fun tied(key: OrderKey): List<T>
}

data class Page<T>(val items: List<T>, val next: T?)

/**
 * One page in the exact AssetOrder, starting after cursor. Rows whose keys
 * tie are always fetched as a whole group and sorted here, so names and ids
 * order them exactly as AssetOrder does.
 */
fun <T : AssetOrder.Sortable> listPage(source: ListingSource<T>, cursor: AssetOrder.Sortable?, limit: Int): Page<T> {
    val head = if (cursor == null) {
        emptyList()
    } else {
        source.tied(OrderKey.of(cursor)).filter { AssetOrder.COMPARATOR.compare(it, cursor) > 0 }.sortedWith(AssetOrder.COMPARATOR)
    }
    var rest = source.after(cursor?.let(OrderKey::of), limit + 1)
    if (rest.size > limit) {
        val last = rest.last()
        rest = rest.filter { compareOrderKeys(it, last) != 0 } + source.tied(OrderKey.of(last))
    }
    val ordered = head + rest.sortedWith(AssetOrder.COMPARATOR)
    val items = ordered.take(limit)
    return Page(items, if (ordered.size > limit) items.lastOrNull() else null)
}

/** A folder's assets in Postgres, served by the assets_folder_order index (V1__initial.sql). */
class FolderListing(private val jdbc: JdbcClient, private val folderId: UUID) : ListingSource<StoredAsset> {
    override fun after(key: OrderKey?, limit: Int): List<StoredAsset> =
        bind(jdbc.sql(afterSql(key)), key, limit).query(AssetRows::fromRow).list()

    override fun tied(key: OrderKey): List<StoredAsset> = bind(jdbc.sql(TIED_SQL), key, null).query(AssetRows::fromRow).list()

    internal fun afterSql(key: OrderKey?): String {
        val where = if (key == null) "" else "and $ORDER_ROW < $KEY_ROW"
        return "select ${AssetRows.COLUMNS} from assets a where a.folder_id = :folderId $where order by $ORDER_BY limit :limit"
    }

    internal fun bind(statement: JdbcClient.StatementSpec, key: OrderKey?, limit: Int?): JdbcClient.StatementSpec {
        statement.param("folderId", folderId)
        if (limit != null) {
            statement.param("limit", limit)
        }
        if (key == null) {
            return statement
        }
        val date = key.capturedOn
        return statement
            .param("hasYear", date != null)
            .param("year", date?.year ?: 0)
            .param("hasMonth", date?.month != null)
            .param("month", date?.month ?: 0)
            .param("hasDay", date?.day != null)
            .param("day", date?.day ?: 0)
            .param("uploadedAt", Instant.ofEpochMilli(key.uploadedAtMillis).forDb())
    }

    internal companion object {
        private val ORDER_COLUMNS = listOf(
            "(a.captured_year is not null)",
            "coalesce(a.captured_year, 0)",
            "(a.captured_month is not null)",
            "coalesce(a.captured_month, 0)",
            "(a.captured_day is not null)",
            "coalesce(a.captured_day, 0)",
            "a.uploaded_at",
        )
        private val ORDER_ROW = ORDER_COLUMNS.joinToString(", ", "(", ")")
        private val ORDER_BY = ORDER_COLUMNS.joinToString(", ") { "$it desc" }
        private const val KEY_ROW = "(cast(:hasYear as boolean), cast(:year as int), cast(:hasMonth as boolean), cast(:month as int), " +
            "cast(:hasDay as boolean), cast(:day as int), cast(:uploadedAt as timestamptz))"
        val TIED_SQL = "select ${AssetRows.COLUMNS} from assets a where a.folder_id = :folderId and $ORDER_ROW = $KEY_ROW"
    }
}
