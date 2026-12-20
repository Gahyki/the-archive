package archive.api.tags

import archive.api.access.AccessCheck
import archive.api.access.AccessRequest
import archive.api.access.AssetAction
import archive.api.access.assetNotFound
import archive.api.access.ref
import archive.api.assets.AssetRows
import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.CapturedOnSource
import archive.api.contract.PartialDate
import archive.api.contract.PeopleListResponse
import archive.api.contract.Person
import archive.api.contract.PersonNames
import archive.api.contract.ValidSetTags
import archive.api.db.RowLock
import archive.api.db.inTransaction
import archive.api.db.nowMillis
import archive.api.db.uuid
import archive.api.db.uuidArray
import archive.api.folders.FolderRows
import archive.api.http.ApiException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

@Service
class TagService(
    private val assets: AssetRows,
    private val folders: FolderRows,
    private val access: AccessCheck,
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    private val clock: Clock,
) {
    /**
     * Replaces the asset's tags. A capturedOn equal to the current one keeps
     * its source, so saving people alone doesn't turn a date from the file into "user".
     */
    fun setTags(account: Account, assetId: UUID, tags: ValidSetTags): Asset {
        val (asset, folder) = assets.withFolder(assetId)
        access.require(account, AccessRequest.OnAsset(AssetAction.TAG, asset.ref(), folder.ref()))
        val date = tags.capturedOn
        if (date != null && date != asset.asset.capturedOn && isInTheFuture(date, clock.nowMillis())) {
            throw ApiException.invalid("That date hasn't happened yet.")
        }
        val names = uniqueNames(tags.people)
        return transactions.inTransaction {
            val current = assets.load(assetId, RowLock.FOR_UPDATE) ?: throw assetNotFound()
            val source = when {
                date == null -> null
                date == current.asset.capturedOn -> current.asset.capturedOnSource
                else -> CapturedOnSource.USER
            }
            jdbc.sql(
                """
                update assets set captured_year = :year, captured_month = :month, captured_day = :day, captured_on_source = :source
                 where id = :id
                """,
            )
                .param("id", assetId)
                .param("year", date?.year)
                .param("month", date?.month)
                .param("day", date?.day)
                .param("source", source?.wire)
                .update()
            val personIds = findOrCreatePeople(names)
            jdbc.sql("delete from asset_people where asset_id = :id").param("id", assetId).update()
            jdbc.sql("insert into asset_people (asset_id, person_id) select :id, unnest(cast(:people as uuid[]))")
                .param("id", assetId)
                .param("people", uuidArray(personIds))
                .update()
            assets.load(assetId) ?: throw assetNotFound()
        }.asset
    }

    /**
     * People tagged on at least one asset in a folder the account may list.
     * The query matches the start of the name or of any word in it.
     */
    fun listPeople(account: Account, query: String?, limit: Int): PeopleListResponse {
        val folderIds = access.listable(account, folders.all()).map { it.id }
        if (folderIds.isEmpty()) {
            return PeopleListResponse(emptyList())
        }
        val key = PersonNames.key(query.orEmpty())
        val people = jdbc.sql(
            """
            select p.id, p.name from people p
             where exists (
                     select 1 from asset_people ap join assets a on a.id = ap.asset_id
                      where ap.person_id = p.id and a.folder_id = any(cast(:folders as uuid[])))
               and (cast(:key as text) = '' or starts_with(p.name_key, cast(:key as text))
                    or strpos(p.name_key, ' ' || cast(:key as text)) > 0)
             order by starts_with(p.name_key, cast(:key as text)) desc, p.name_key, p.id
             limit :limit
            """,
        )
            .param("folders", uuidArray(folderIds))
            .param("key", key)
            .param("limit", limit)
            .query { rs, _ -> Person(rs.uuid("id"), rs.getString("name")) }
            .list()
        return PeopleListResponse(people)
    }

    /**
     * Each name's person, made when new. A person keeps the spelling it was first made with.
     * New people go in in key order, so two saves of the same new names can't deadlock.
     */
    private fun findOrCreatePeople(unordered: List<String>): List<UUID> {
        if (unordered.isEmpty()) {
            return emptyList()
        }
        val names = unordered.sortedBy(PersonNames::key)
        val keys = names.map(PersonNames::key)
        jdbc.sql(
            """
            insert into people (name, name_key) select * from unnest(cast(:names as text[]), cast(:keys as text[]))
            on conflict (name_key) do nothing
            """,
        )
            .param("names", names.toTypedArray())
            .param("keys", keys.toTypedArray())
            .update()
        return jdbc.sql("select id from people where name_key = any(cast(:keys as text[]))")
            .param("keys", keys.toTypedArray())
            .query { rs, _ -> rs.uuid("id") }
            .list()
    }

    internal companion object {
        /** One name per person; the first spelling wins. */
        private fun uniqueNames(names: List<String>): List<String> = names.distinctBy(PersonNames::key)

        /** Whether even the first day the date could mean is after tomorrow (UTC), so no time zone makes it today. */
        fun isInTheFuture(date: PartialDate, now: Instant): Boolean =
            LocalDate.of(date.year, date.month ?: 1, date.day ?: 1).atStartOfDay(ZoneOffset.UTC).toInstant()
                .isAfter(now.plus(Duration.ofDays(1)))
    }
}
