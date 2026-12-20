package archive.api.assets

import archive.api.catchup.CatchUp
import archive.api.contract.AcceptedMime
import archive.api.contract.Asset
import archive.api.contract.AssetKind
import archive.api.contract.AssetListResponse
import archive.api.contract.AssetPages
import archive.api.contract.CapturedOnSource
import archive.api.contract.DerivativeState
import archive.api.contract.ErrorCode
import archive.api.contract.PartialDate
import archive.api.contract.ViewGrantResponse
import archive.api.contract.Visibility
import archive.api.folders.FolderRows
import archive.api.grants.GrantRequest
import archive.api.testing.MetadataHttpTest
import archive.api.testing.blobInfo
import archive.api.testing.newBlobId
import archive.api.testing.storeError
import archive.api.storeclient.StoreRequestException
import archive.api.testing.TestAccounts
import archive.openapi.RequestCheck
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.TestPropertySource
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Base64
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestPropertySource(properties = ["archive.test.app=assets"])
class AssetsHttpTest : MetadataHttpTest() {
    @Autowired
    lateinit var catchUp: CatchUp

    private fun folder(caller: Caller = premium): UUID = createFolder(caller, unique("Folder")).id

    private fun pending(): List<Pair<String, Int>> =
        jdbc.sql("select blob_id, attempts from blob_deletions order by requested_at, blob_id")
            .query { rs, _ -> rs.getString("blob_id") to rs.getInt("attempts") }
            .list()

    private fun assetRow(id: UUID) = row("assets", id)

    @Test
    fun `details - name, size, type, upload time, uploader and tags, with no blob id`() {
        val folderId = folder()
        val info = blobInfo(AcceptedMime.HEIC, 2_345_678, PartialDate(2010, 6, 15), DerivativeState.PENDING)
        val file = uploadFile(premium, folderId, "IMG_0001.HEIC", info)
        val answer = premium2.get("/api/assets/${file.assetId}")
        assertEquals(200, answer.status)
        val expected = Asset(
            id = file.assetId, folderId = folderId, name = "IMG_0001.HEIC", kind = AssetKind.IMAGE, mime = AcceptedMime.HEIC,
            size = 2_345_678, uploadedAt = clock.instant(), uploaderSub = TestAccounts.PREMIUM.sub,
            uploaderEmail = TestAccounts.PREMIUM.email, capturedOn = PartialDate(2010, 6, 15),
            capturedOnSource = CapturedOnSource.FILE, people = emptyList(), derivative = DerivativeState.PENDING,
        )
        assertEquals(expected, read<Asset>(answer))
        assertFalse("blobId" in answer.text)
        assertFalse(info.blobId in answer.text)
        assertEquals(404, premium.get("/api/assets/00000000-0000-4000-8000-00000000abcd").status)
        assertEquals(400, premium.get("/api/assets/not-a-uuid", RequestCheck.INVALID).status)
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `assets in someone else's private or shared folder are hidden everywhere`(visibility: Visibility) {
        val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        val assetId = insertAsset(hidden, "p.jpg", TestAccounts.OTHER_PREMIUM)
        val before = assetRow(assetId)
        assertEquals(404, premium.get("/api/assets/$assetId").status)
        assertEquals(404, premium.get("/api/folders/$hidden/assets").status)
        assertEquals(404, premium.post("/api/assets/$assetId/view").status)
        assertEquals(404, premium.put("/api/assets/$assetId/tags", """{"capturedOn":null,"people":[]}""").status)
        assertEquals(404, premium.patch("/api/assets/$assetId", """{"name":"x"}""").status)
        val stayPut = premium.patch("/api/assets/$assetId", """{"folderId":"$hidden"}""")
        assertEquals(404, stayPut.status, "a move to the folder it's already in")
        assertFalse("p.jpg" in stayPut.text)
        assertEquals(404, premium.delete("/api/assets/$assetId").status)
        assertEquals(before, assetRow(assetId))
        assertEquals(200, premium2.get("/api/assets/$assetId").status)
    }

    @Test
    fun `a folder lists in the one order, a page at a time`() {
        val folderId = folder()
        fun upload(name: String, capturedOn: PartialDate?) {
            clock.advance(Duration.ofSeconds(1))
            uploadFile(premium, folderId, name, blobInfo(capturedOn = capturedOn))
        }
        upload("old-no-date.jpg", null)
        upload("2010.jpg", PartialDate(2010))
        upload("2010-06-15.jpg", PartialDate(2010, 6, 15))
        upload("new-no-date.jpg", null)
        upload("2012-01.jpg", PartialDate(2012, 1))
        upload("2010-06-15-later-upload.jpg", PartialDate(2010, 6, 15))

        val names = mutableListOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val query = if (cursor == null) "?limit=4" else "?limit=4&cursor=${URLEncoder.encode(cursor, StandardCharsets.UTF_8)}"
            val answer = premium2.get("/api/folders/$folderId/assets$query")
            assertEquals(200, answer.status)
            val page = read<AssetListResponse>(answer)
            assertEquals(folderId, page.folder.id)
            names += page.assets.map { it.name }
            cursor = page.nextCursor
            pages += 1
        } while (cursor != null)
        assertEquals(2, pages)
        assertEquals(
            listOf("2012-01.jpg", "2010-06-15-later-upload.jpg", "2010-06-15.jpg", "2010.jpg", "new-no-date.jpg", "old-no-date.jpg"),
            names,
        )
        val all = read<AssetListResponse>(premium.get("/api/folders/$folderId/assets"))
        assertEquals(6, all.assets.size)
        assertNull(all.nextCursor)
    }

    @Test
    fun `bad list queries are refused`() {
        val folderId = folder()
        assertEquals(400, premium.get("/api/folders/$folderId/assets?cursor=nope").status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?cursor=", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?limit=0", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?limit=501", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?limit=ten", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?limit=1&limit=2", RequestCheck.INVALID).status)
        assertEquals(400, premium.get("/api/folders/$folderId/assets?x=%C3%28", RequestCheck.INVALID).status, "not UTF-8")
        uploadFile(premium, folderId, "one.jpg")
        for (u in listOf("+1000000000-01-01T00:00:00Z", "+300000-01-01T00:00:00Z", "+10000-01-01T00:00:00Z")) {
            val body = """{"i":"00000000-0000-4000-8000-000000000123","n":"a.jpg","u":"$u","c":null}"""
            val cursor = Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray())
            val answer = premium.get("/api/folders/$folderId/assets?cursor=$cursor")
            assertEquals(400, answer.status, u)
            assertEquals("cursor: That isn't a page cursor from this list.", message(answer))
        }
        assertEquals(404, premium.get("/api/folders/00000000-0000-4000-8000-00000000abcd/assets").status)
    }

    @Test
    fun `a page holds 100 assets unless the caller asks for up to 500`() {
        val folderId = folder()
        jdbc.sql(
            """
            insert into assets (folder_id, blob_id, name, kind, mime, size, uploader_sub, uploader_email)
            select :folder, md5(random()::text || n), 'bulk-' || n || '.jpg', 'image', 'image/jpeg', 1, :sub, :email
              from generate_series(1, 501) as n
            """,
        )
            .param("folder", folderId)
            .param("sub", TestAccounts.PREMIUM.sub)
            .param("email", TestAccounts.PREMIUM.email)
            .update()
        val first = read<AssetListResponse>(premium.get("/api/folders/$folderId/assets"))
        assertEquals(AssetPages.DEFAULT_SIZE, first.assets.size)
        assertNotNull(first.nextCursor)
        val most = read<AssetListResponse>(premium.get("/api/folders/$folderId/assets?limit=500"))
        assertEquals(AssetPages.MAX_SIZE, most.assets.size)
        val rest = read<AssetListResponse>(premium.get("/api/folders/$folderId/assets?limit=500&cursor=${most.nextCursor}"))
        assertEquals(1, rest.assets.size)
        assertNull(rest.nextCursor)
    }

    @Test
    fun `rename and move - the uploader or the owner`() {
        val from = folder()
        val to = folder(owner)
        val file = uploadFile(premium, from, "before.jpg")
        val byOther = premium2.patch("/api/assets/${file.assetId}", """{"name":"theirs.jpg"}""")
        assertEquals(403, byOther.status)
        assertEquals("forbidden", byOther.errorCode())
        assertEquals(403, premium2.patch("/api/assets/${file.assetId}", """{"folderId":"$to"}""").status)
        val stayPut = premium2.patch("/api/assets/${file.assetId}", """{"folderId":"$from"}""")
        assertEquals(403, stayPut.status, "a move to the folder it's already in needs the same right")
        val unchanged = premium.patch("/api/assets/${file.assetId}", """{"folderId":"$from"}""")
        assertEquals(200, unchanged.status)
        assertEquals(from, read<Asset>(unchanged).folderId)

        val renamed = premium.patch("/api/assets/${file.assetId}", """{"name":"  after.jpg "}""")
        assertEquals(200, renamed.status)
        assertEquals("after.jpg", read<Asset>(renamed).name)
        val moved = read<Asset>(owner.patch("/api/assets/${file.assetId}", """{"folderId":"$to","name":"owner.jpg"}"""))
        assertEquals(to to "owner.jpg", moved.folderId to moved.name)

        for (visibility in listOf(Visibility.PRIVATE, Visibility.SHARED)) {
            val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
            assertEquals(404, owner.patch("/api/assets/${file.assetId}", """{"folderId":"$hidden"}""").status, visibility.wire)
        }
        assertEquals(404, owner.patch("/api/assets/${file.assetId}", """{"folderId":"00000000-0000-4000-8000-00000000abce"}""").status)
        assertEquals(400, owner.patch("/api/assets/${file.assetId}", """{"name":"a/b.jpg"}""", RequestCheck.INVALID).status)
        assertEquals(400, owner.patch("/api/assets/${file.assetId}", "{}", RequestCheck.INVALID).status)
    }

    @Test
    fun `delete - the row goes at once and the store deletes the blob`() {
        val folderId = folder()
        val file = uploadFile(premium, folderId, "gone.jpg")
        assertEquals(403, premium2.delete("/api/assets/${file.assetId}").status)
        assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
        assertEquals(404, premium.get("/api/assets/${file.assetId}").status)
        assertFalse(store.blobs.containsKey(file.blobId))
        assertEquals(emptyList(), pending())
        assertEquals(GrantRequest.Delete(TestAccounts.PREMIUM.sub, file.blobId), grants.last())
        assertEquals(listOf(Duration.ofSeconds(3)), store.timeoutsOf("delete ${file.blobId}"), "catch-up calls wait 3 s")
    }

    @Test
    fun `with the PC off deletes wait, and the next delete the store answers catches up on all of them`() {
        val folderId = folder()
        val files = (0 until 6).map { uploadFile(premium, folderId, "$it.jpg") }
        store.down = true
        for (file in files.take(5)) {
            val deletesBefore = store.callsTo("delete").size
            assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
            assertEquals(deletesBefore + 1, store.callsTo("delete").size, "with no answer, only its own blob")
        }
        assertEquals(listOf(1, 1, 1, 1, 1), pending().map { it.second })

        store.down = false
        assertEquals(204, premium.delete("/api/assets/${files[5].assetId}").status)
        assertEquals(emptyList(), pending())
        for (file in files) {
            assertFalse(store.blobs.containsKey(file.blobId))
        }
    }

    @Test
    fun `a refusal keeps the row, and a call that doesn't reach the store doesn't retry`() {
        val folderId = folder()
        val kept = uploadFile(premium, folderId, "kept.jpg")
        val other = uploadFile(premium, folderId, "other.jpg")
        store.deleteErrors[kept.blobId] = storeError(500, ErrorCode.INTERNAL)
        assertEquals(204, premium.delete("/api/assets/${kept.assetId}").status)
        premium.post("/api/assets/${other.assetId}/view")
        assertEquals(listOf(kept.blobId to 2), pending())
        store.deleteErrors.clear()
        premium.get("/api/assets/${other.assetId}")
        assertEquals(1, pending().size)
        premium.post("/api/assets/${other.assetId}/view")
        assertEquals(emptyList(), pending())
    }

    @Test
    fun `rows the store keeps refusing go to the back of the line`() {
        val folderId = folder()
        val refused = (0 until CatchUp.CONCURRENCY).map {
            val file = uploadFile(premium, folderId, "refused-$it.jpg")
            store.deleteErrors[file.blobId] = storeError(500, ErrorCode.INTERNAL)
            assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
            file
        }
        val later = uploadFile(premium, folderId, "later.jpg")
        store.down = true
        assertEquals(204, premium.delete("/api/assets/${later.assetId}").status)
        store.down = false

        repeat(3) { catchUp.run(emptyList(), answered = true, budget = Duration.ZERO) }
        assertFalse(store.blobs.containsKey(later.blobId), "the row queued last still gets its turn")
        assertEquals(refused.map { it.blobId }.sorted(), pending().map { it.first }.sorted())
    }

    @Test
    fun `a catch-up stops starting requests when its time is spent`() {
        val folderId = folder()
        val files = (0 until 12).map { uploadFile(premium, folderId, "slow-$it.jpg") }
        store.down = true
        for (file in files) {
            premium.delete("/api/assets/${file.assetId}")
        }
        store.down = false
        store.delay = Duration.ofMillis(40)
        catchUp.run(emptyList(), answered = true, budget = Duration.ofMillis(60))
        val left = pending().size
        assertTrue(left > 0 && left <= files.size - CatchUp.CONCURRENCY, "$left left")
    }

    @Test
    fun `a 404 without the store's own error body isn't counted as deleted`() {
        val file = uploadFile(premium, folder(), "proxy.jpg")
        store.deleteErrors[file.blobId] = StoreRequestException("The store answered 404.", 404, null)
        assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
        assertEquals(listOf(file.blobId to 1), pending())
    }

    @Test
    fun `the store's 404 for a route it doesn't have isn't counted as deleted`() {
        val file = uploadFile(premium, folder(), "older-store.jpg")
        store.deleteErrors[file.blobId] = storeError(404, ErrorCode.NO_ROUTE, "Not found.")
        assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
        assertEquals(listOf(file.blobId to 1), pending())
    }

    @Test
    fun `the tunnel's own error page isn't an answer from the store`() {
        val folderId = folder()
        val file = uploadFile(premium, folderId, "tunnel.jpg")
        val other = uploadFile(premium, folderId, "other.jpg")
        store.tunnelOnly = true
        assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
        assertEquals(listOf(file.blobId to 1), pending())
        val deletesBefore = store.callsTo("delete").size
        assertEquals(200, premium.post("/api/assets/${other.assetId}/view").status)
        assertEquals(deletesBefore, store.callsTo("delete").size, "no retries")
        assertEquals(listOf(file.blobId to 1), pending())
    }

    @Test
    fun `view - a grant for this one blob, and the derivative state catches up`() {
        val folderId = folder()
        val file = uploadFile(premium, folderId, "clip.mov", blobInfo(AcceptedMime.QUICKTIME, derivative = DerivativeState.PENDING))
        val answer = premium2.post("/api/assets/${file.assetId}/view")
        assertEquals(200, answer.status)
        val view = read<ViewGrantResponse>(answer)
        assertEquals(file.blobId, view.blobId)
        assertEquals(store.publicUrl, view.storeUrl)
        assertEquals(GrantRequest.View(TestAccounts.OTHER_PREMIUM.sub, file.assetId, file.blobId, "clip.mov"), grants.forToken(view.grant))
        assertEquals(clock.instant().plusSeconds(30 * 60), view.expiresAt)
        assertTrue("info ${file.blobId}" in store.calls)

        val info = assertNotNull(store.blobs[file.blobId])
        store.blobs[file.blobId] = info.copy(blobId = newBlobId(), derivative = DerivativeState.READY)
        assertEquals(200, premium2.post("/api/assets/${file.assetId}/view").status)
        assertEquals(DerivativeState.PENDING, read<Asset>(premium.get("/api/assets/${file.assetId}")).derivative, "another blob's state isn't saved")

        store.blobs[file.blobId] = info.copy(derivative = DerivativeState.READY)
        premium2.post("/api/assets/${file.assetId}/view")
        assertEquals(DerivativeState.READY, read<Asset>(premium.get("/api/assets/${file.assetId}")).derivative)
        assertEquals(listOf(Duration.ofSeconds(2)), store.timeoutsOf("info ${file.blobId}").distinct(), "a view waits 2 s for the store")

        store.down = true
        store.blobs[file.blobId] = info.copy(derivative = DerivativeState.FAILED)
        assertEquals(200, premium.post("/api/assets/${file.assetId}/view").status, "the grant comes back even when the PC is off")
        assertEquals(DerivativeState.READY, read<Asset>(premium.get("/api/assets/${file.assetId}")).derivative)
    }

    @Test
    fun `a move into a folder that a recursive delete is removing answers 404, not a deadlock`() {
        val top = folder()
        val inner = createFolder(premium, unique("Inner"), top).id
        val file = uploadFile(premium, top, "moving.jpg")
        sideConnection().use { deleter ->
            deleter.run("select pg_advisory_xact_lock(?)", FolderRows.TREE_LOCK_KEY)
            deleter.run("select id from folders where id in (?, ?) order by id for update", top, inner)
            val move = inBackground { premium.patch("/api/assets/${file.assetId}", """{"folderId":"$inner"}""") }
            untilSomeoneWaits()
            deleter.run("select id from assets where folder_id in (?, ?) for update", top, inner)
            deleter.run("delete from assets where folder_id in (?, ?)", top, inner)
            deleter.run("delete from folders where id = ?", inner)
            deleter.run("delete from folders where id = ?", top)
            deleter.commit()
            val answer = move.get()
            assertEquals(404, answer.status, answer.toString())
        }
    }
}
