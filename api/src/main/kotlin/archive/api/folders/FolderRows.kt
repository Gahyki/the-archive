package archive.api.folders

import archive.api.contract.Folder
import archive.api.contract.Visibility
import archive.api.db.RowLock
import archive.api.db.forDb
import archive.api.db.instant
import archive.api.db.uuid
import archive.api.db.uuidArray
import archive.api.db.uuidOrNull
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** The folders table. */
@Component
class FolderRows(private val jdbc: JdbcClient) {
    fun load(id: UUID, lock: RowLock = RowLock.NONE): Folder? =
        jdbc.sql("select $COLUMNS from folders where id = :id ${lock.sql}")
            .param("id", id)
            .query(::folder)
            .optional()
            .orElse(null)

    fun all(): List<Folder> = jdbc.sql("select $COLUMNS from folders order by lower(name), id").query(::folder).list()

    fun insert(parentId: UUID, name: String, visibility: Visibility, ownerSub: String, now: Instant): Folder =
        jdbc.sql(
            """
            insert into folders (parent_id, name, visibility, owner_sub, created_at, updated_at)
            values (:parentId, :name, :visibility, :ownerSub, :now, :now)
            returning $COLUMNS
            """,
        )
            .param("parentId", parentId)
            .param("name", name)
            .param("visibility", visibility.wire)
            .param("ownerSub", ownerSub)
            .param("now", now.forDb())
            .query(::folder)
            .single()

    /** null when the folder is gone. */
    fun update(id: UUID, name: String?, parentId: UUID?, now: Instant): Folder? =
        jdbc.sql(
            """
            update folders set name = coalesce(cast(:name as text), name), parent_id = coalesce(cast(:parentId as uuid), parent_id),
                   updated_at = :now
             where id = :id
            returning $COLUMNS
            """,
        )
            .param("id", id)
            .param("name", name)
            .param("parentId", parentId)
            .param("now", now.forDb())
            .query(::folder)
            .optional()
            .orElse(null)

    /** Whether folderId is candidateParentId or one of its ancestors. */
    fun isSelfOrAncestor(folderId: UUID, candidateParentId: UUID): Boolean =
        jdbc.sql(
            """
            with recursive up (id, parent_id) as (
              select id, parent_id from folders where id = :candidate
              union
              select f.id, f.parent_id from folders f join up on f.id = up.parent_id
            )
            select exists (select 1 from up where id = :folderId)
            """,
        )
            .param("candidate", candidateParentId)
            .param("folderId", folderId)
            .query(Boolean::class.java)
            .single()

    /** The folder and every folder below it; empty when it is gone. */
    fun tree(id: UUID): List<UUID> =
        jdbc.sql(
            """
            with recursive down (id) as (
              select id from folders where id = :id
              union
              select f.id from folders f join down on f.parent_id = down.id
            )
            select id from down
            """,
        )
            .param("id", id)
            .query { rs, _ -> rs.uuid("id") }
            .list()

    /** Locked in id order, so two deletes never wait on each other in a circle. */
    fun lockAll(ids: List<UUID>): List<Folder> =
        jdbc.sql("select $COLUMNS from folders where id = any(cast(:ids as uuid[])) order by id for update")
            .param("ids", uuidArray(ids))
            .query(::folder)
            .list()

    fun hasChildrenOrAssets(id: UUID): Boolean =
        jdbc.sql(
            """
            select exists (select 1 from folders where parent_id = :id)
                or exists (select 1 from assets where folder_id = :id)
            """,
        )
            .param("id", id)
            .query(Boolean::class.java)
            .single()

    fun delete(ids: List<UUID>) {
        jdbc.sql("delete from folders where id = any(cast(:ids as uuid[]))").param("ids", uuidArray(ids)).update()
    }

    /** Serializes folder moves and recursive deletes, so no move can make a cycle. */
    fun lockTree() {
        jdbc.sql("select pg_advisory_xact_lock(:key)").param("key", TREE_LOCK_KEY).query { _, _ -> true }.list()
    }

    companion object {
        /** "FOLD" in ASCII. */
        const val TREE_LOCK_KEY = 0x464f4c44L

        private const val COLUMNS = "id, parent_id, name, visibility, owner_sub, created_at"

        private fun folder(rs: ResultSet, @Suppress("UNUSED_PARAMETER") row: Int) = Folder(
            id = rs.uuid("id"),
            parentId = rs.uuidOrNull("parent_id"),
            name = rs.getString("name"),
            visibility = Visibility.fromWire(rs.getString("visibility")) ?: error("folders.visibility out of range"),
            ownerSub = rs.getString("owner_sub"),
            createdAt = rs.instant("created_at"),
        )
    }
}
