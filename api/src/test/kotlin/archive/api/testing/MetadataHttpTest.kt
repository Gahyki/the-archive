package archive.api.testing

import archive.api.config.ApiConfig
import archive.api.contract.AcceptedMime
import archive.api.contract.Account
import archive.api.contract.Asset
import archive.api.contract.Folder
import archive.api.contract.Folders
import archive.api.contract.UploadGrantResponse
import archive.api.contract.Visibility
import archive.api.storeclient.StoreBlobInfo
import archive.grant.TestClock
import archive.openapi.RequestCheck
import archive.openapi.SpecResponse
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Connection
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Base for the HTTP tests of folders, assets, tags and uploads: the real api
 * and Postgres, with the store, grants and clock of MetadataBeans. Each
 * subclass names its own app (archive.test.app), so it gets its own database.
 */
@Import(MetadataBeans::class)
abstract class MetadataHttpTest : ApiHttpTest() {
    @Autowired
    lateinit var store: FakeStore

    @Autowired
    lateinit var grants: FakeGrants

    @Autowired
    lateinit var clock: TestClock

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var config: ApiConfig

    /** A name no other test in this app uses. */
    fun unique(prefix: String): String = "$prefix ${names.incrementAndGet()}"

    /** Each test starts with the PC on, the clock at START and nothing queued for the store. */
    @BeforeEach
    fun resetStore() {
        store.reset()
        clock.now = START
        jdbc.sql("delete from blob_deletions").update()
        jdbc.sql("delete from upload_reclaims").update()
    }

    /** Requests as one account, each held to the spec. */
    inner class Caller(private val account: Account) {
        private fun headers() = TestAccounts.headers(account, origin = true)

        fun get(path: String, check: RequestCheck = RequestCheck.VALID) = http.get(path, headers(), check)

        fun post(path: String, json: String? = null, check: RequestCheck = RequestCheck.VALID) = http.post(path, json, headers(), check)

        fun put(path: String, json: String, check: RequestCheck = RequestCheck.VALID) = http.put(path, json, headers(), check)

        fun patch(path: String, json: String, check: RequestCheck = RequestCheck.VALID) = http.patch(path, json, headers(), check)

        fun delete(path: String, check: RequestCheck = RequestCheck.VALID) = http.delete(path, headers(), check)
    }

    val owner get() = Caller(TestAccounts.OWNER)
    val premium get() = Caller(TestAccounts.PREMIUM)
    val premium2 get() = Caller(TestAccounts.OTHER_PREMIUM)
    val member get() = Caller(TestAccounts.MEMBER)

    fun createFolder(caller: Caller, name: String, parentId: UUID = Folders.PUBLIC_ROOT_ID): Folder {
        val answer = caller.post("/api/folders", """{"parentId":"$parentId","name":${quote(name)}}""")
        assertEquals(201, answer.status, answer.toString())
        return read(answer)
    }

    fun startUpload(
        caller: Caller,
        folderId: UUID,
        name: String = "photo.jpg",
        size: Long = 1000,
        mime: AcceptedMime = AcceptedMime.JPEG,
    ): UploadGrantResponse {
        val answer = caller.post("/api/uploads", """{"folderId":"$folderId","name":${quote(name)},"size":$size,"mime":"${mime.wire}"}""")
        assertEquals(201, answer.status, answer.toString())
        return read(answer)
    }

    data class Uploaded(val assetId: UUID, val blobId: String)

    /** Uploads one file through the api and the fake store. */
    fun uploadFile(caller: Caller, folderId: UUID, fileName: String, info: StoreBlobInfo = blobInfo()): Uploaded {
        val started = startUpload(caller, folderId, fileName, info.size, info.mime)
        store.completions[started.upload.id.toString()] = info
        val completed = caller.post("/api/uploads/${started.upload.id}/complete")
        assertEquals(201, completed.status, completed.toString())
        return Uploaded(read<Asset>(completed).id, info.blobId)
    }

    fun insertFolder(name: String, ownerSub: String, parentId: UUID? = Folders.PUBLIC_ROOT_ID, visibility: Visibility = Visibility.PUBLIC): UUID =
        jdbc.sql("insert into folders (parent_id, name, visibility, owner_sub) values (:parent, :name, :visibility, :owner) returning id")
            .param("parent", parentId)
            .param("name", name)
            .param("visibility", visibility.wire)
            .param("owner", ownerSub)
            .query(UUID::class.java)
            .single()

    /**
     * A private or shared folder of ownerSub, put straight into Postgres (the
     * api refuses to make one; the schema allows it). Each owner has one
     * private root, so further ones go below it; shared ones do the same.
     */
    fun insertTierFolder(ownerSub: String, visibility: Visibility): UUID {
        val root = jdbc.sql("select id from folders where parent_id is null and visibility = :visibility and owner_sub = :owner limit 1")
            .param("visibility", visibility.wire)
            .param("owner", ownerSub)
            .query(UUID::class.java)
            .optional()
            .orElse(null)
        val name = visibility.wire.replaceFirstChar { it.uppercase() }
        return if (root == null) insertFolder(name, ownerSub, null, visibility) else insertFolder(unique(name), ownerSub, root, visibility)
    }

    fun insertAsset(folderId: UUID, name: String, uploader: Account, blobId: String = newBlobId()): UUID =
        jdbc.sql(
            """
            insert into assets (folder_id, blob_id, name, kind, mime, size, uploader_sub, uploader_email)
            values (:folder, :blob, :name, 'image', 'image/jpeg', 1, :sub, :email) returning id
            """,
        )
            .param("folder", folderId)
            .param("blob", blobId)
            .param("name", name)
            .param("sub", uploader.sub)
            .param("email", uploader.email)
            .query(UUID::class.java)
            .single()

    fun count(sql: String, vararg params: Pair<String, Any?>): Int =
        params.fold(jdbc.sql("select count(*) from ($sql) x")) { statement, (name, value) -> statement.param(name, value) }
            .query(Int::class.java)
            .single()

    fun row(table: String, id: UUID): Map<String, Any?> =
        jdbc.sql("select * from $table where id = :id").param("id", id).query().singleRow()

    /** A connection of its own, to hold locks while the api runs. Not auto-commit: each statement joins one transaction. */
    fun sideConnection(): Connection =
        TestDatabase.connect(config.databaseUrl!!).also { it.autoCommit = false }

    fun Connection.run(sql: String, vararg values: Any?) {
        prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.execute()
        }
    }

    /** Returns once some backend in this database waits for a lock. */
    fun untilSomeoneWaits() {
        repeat(500) {
            val waiting = jdbc.sql(
                """
                select exists (select 1 from pg_locks l join pg_stat_activity a on a.pid = l.pid
                                where not l.granted and a.datname = current_database())
                """,
            ).query(Boolean::class.java).single()
            if (waiting) {
                return
            }
            Thread.sleep(10)
        }
        fail("Nobody waited for a lock.")
    }

    fun <T> inBackground(work: () -> T): CompletableFuture<T> = CompletableFuture.supplyAsync(work, background)

    final inline fun <reified T> read(answer: SpecResponse): T = TestJson.mapper.readValue(answer.text, T::class.java)

    fun message(answer: SpecResponse): String = answer.json().path("error").path("message").asString()

    companion object {
        /** Where each test's clock starts. */
        val START: Instant = Instant.parse("2026-06-01T12:00:00Z")

        private val background = Executors.newVirtualThreadPerTaskExecutor()
        private val names = AtomicInteger()

        fun quote(text: String): String = TestJson.mapper.writeValueAsString(text)
    }
}
