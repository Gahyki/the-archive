package archive.api.folders

import archive.api.contract.AcceptedMime
import archive.api.contract.AssetListResponse
import archive.api.contract.ErrorCode
import archive.api.contract.Folder
import archive.api.contract.FolderListResponse
import archive.api.contract.Folders
import archive.api.contract.PeopleListResponse
import archive.api.contract.UploadLimits
import archive.api.contract.Visibility
import archive.api.testing.MetadataHttpTest
import archive.api.testing.blobInfo
import archive.api.testing.storeError
import archive.api.storeclient.StoreRequestException
import archive.api.testing.TestAccounts
import archive.openapi.RequestCheck
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.test.context.TestPropertySource
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@TestPropertySource(properties = ["archive.test.app=folders"])
class FoldersHttpTest : MetadataHttpTest() {
    private val root = Folders.PUBLIC_ROOT_ID

    private fun folderRow(id: UUID) = row("folders", id)

    private fun loseCompleteAnswer(caller: Caller, uploadId: UUID): String {
        val info = blobInfo(AcceptedMime.MP4, 1000)
        store.completions[uploadId.toString()] = info
        store.beforeComplete = {
            store.beforeComplete = null
            store.blobs[info.blobId] = info
            throw StoreRequestException("The store did not answer.", null, null)
        }
        assertEquals(503, caller.post("/api/uploads/$uploadId/complete").status)
        return info.blobId
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `lists the public tree, and a private or shared folder only for its owner`(visibility: Visibility) {
        val trips = createFolder(premium, unique("Trips"))
        val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        val listed = read<FolderListResponse>(premium.get("/api/folders")).folders.map { it.id }
        assertTrue(root in listed)
        assertTrue(trips.id in listed)
        assertFalse(hidden in listed)
        assertTrue(hidden in read<FolderListResponse>(premium2.get("/api/folders")).folders.map { it.id })
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `its owner sees a private or shared folder and works in it`(visibility: Visibility) {
        val mine = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        assertEquals(visibility, read<FolderListResponse>(premium2.get("/api/folders")).folders.single { it.id == mine }.visibility)
        val file = uploadFile(premium2, mine, "ours.jpg")
        assertEquals(listOf(file.assetId), read<AssetListResponse>(premium2.get("/api/folders/$mine/assets")).assets.map { it.id })
        assertEquals(200, premium2.post("/api/assets/${file.assetId}/view").status)
        val person = unique("Shay")
        assertEquals(200, premium2.put("/api/assets/${file.assetId}/tags", """{"capturedOn":null,"people":[${quote(person)}]}""").status)
        val query = "/api/people?q=${URLEncoder.encode(person, StandardCharsets.UTF_8)}"
        assertEquals(listOf(person), read<PeopleListResponse>(premium2.get(query)).people.map { it.name })
        assertEquals(emptyList(), read<PeopleListResponse>(premium.get(query)).people)
    }

    @Test
    fun `makes public folders owned by their creator`() {
        val name = unique("Family")
        val folder = createFolder(premium, "  $name ")
        assertEquals(name, folder.name)
        assertEquals(Visibility.PUBLIC, folder.visibility)
        assertEquals(TestAccounts.PREMIUM.sub, folder.ownerSub)
        assertEquals(root, folder.parentId)
        assertEquals(clock.instant(), folder.createdAt)
    }

    @ParameterizedTest
    @CsvSource(
        quoteCharacter = '"',
        value = [
            "PRIVATE, private_folders_not_supported, Private folders aren't supported yet.",
            "SHARED, shared_folders_not_supported, Shared folders aren't supported yet.",
        ],
    )
    fun `refuses private and shared folders for now with a clear error, a move of one included`(
        visibility: Visibility,
        code: String,
        text: String,
    ) {
        val name = unique("Secret")
        val answer = owner.post("/api/folders", """{"parentId":"$root","name":"$name","visibility":"${visibility.wire}"}""")
        assertEquals(422, answer.status)
        assertEquals(code, answer.errorCode())
        assertEquals(text, message(answer))
        assertEquals(0, count("select 1 from folders where name = :name", "name" to name))

        val parent = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        val child = insertFolder(unique("Below"), TestAccounts.OTHER_PREMIUM.sub, parent, visibility)
        val moved = premium2.patch("/api/folders/$child", """{"parentId":"$parent"}""")
        assertEquals(422, moved.status)
        assertEquals(code, moved.errorCode())
    }

    @Test
    fun `refuses a sibling name that differs only in case, a missing parent and bad names`() {
        val name = unique("Photos")
        createFolder(premium, name)
        val clash = premium2.post("/api/folders", """{"parentId":"$root","name":"${name.uppercase()}"}""")
        assertEquals(409, clash.status)
        val missing = premium.post("/api/folders", """{"parentId":"00000000-0000-4000-8000-00000000ffff","name":"x"}""")
        assertEquals(404, missing.status)
        for (bad in listOf("a/b", "..", "", "x".repeat(256))) {
            val answer = premium.post("/api/folders", """{"parentId":"$root","name":"$bad"}""", RequestCheck.INVALID)
            assertEquals(400, answer.status, bad)
        }
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `someone else's private or shared folder looks missing, and takes no children`(visibility: Visibility) {
        val hidden = insertTierFolder(TestAccounts.OWNER.sub, visibility)
        val child = insertFolder(unique("Below"), TestAccounts.OWNER.sub, hidden, visibility)
        assertEquals(404, premium.post("/api/folders", """{"parentId":"$hidden","name":"In"}""").status)
        assertEquals(404, premium.patch("/api/folders/$hidden", """{"name":"Renamed"}""").status)
        assertEquals(404, premium.delete("/api/folders/$hidden").status)

        val before = folderRow(child)
        val stayPut = premium.patch("/api/folders/$child", """{"parentId":"$hidden"}""")
        assertEquals(404, stayPut.status, "a move to the parent it already has")
        assertFalse(child.toString() in stayPut.text)
        assertEquals(before, folderRow(child))

        val mine = createFolder(premium, unique("Mine"))
        val mineBefore = folderRow(mine.id)
        assertEquals(404, premium.patch("/api/folders/${mine.id}", """{"parentId":"$child"}""").status)
        assertEquals(mineBefore, folderRow(mine.id))
    }

    @Test
    fun `members are refused`() {
        assertEquals(403, member.get("/api/folders").status)
    }

    @Test
    fun `rename - the creator or the owner, never the top folder`() {
        val folder = createFolder(premium, unique("Rename me"))
        assertEquals(403, premium2.patch("/api/folders/${folder.id}", """{"name":"Nope"}""").status)
        assertEquals(200, premium.patch("/api/folders/${folder.id}", """{"name":"${unique("Renamed")}"}""").status)
        val byOwner = owner.patch("/api/folders/${folder.id}", """{"name":"${unique("Owner renamed")}"}""")
        assertEquals(200, byOwner.status)
        assertEquals(TestAccounts.PREMIUM.sub, read<Folder>(byOwner).ownerSub)
        val top = owner.patch("/api/folders/$root", """{"name":"Top"}""")
        assertEquals(403, top.status)
        assertEquals("The top folder can't be renamed, moved or deleted.", message(top))
        val taken = createFolder(premium, unique("Taken"))
        assertEquals(409, premium.patch("/api/folders/${folder.id}", """{"name":"${taken.name.lowercase()}"}""").status)
    }

    @Test
    fun `move - into another folder, never into itself or below itself`() {
        val a = createFolder(premium, unique("A"))
        val b = createFolder(premium, unique("B"))
        val aChild = createFolder(premium, unique("A child"), a.id)
        val moved = premium.patch("/api/folders/${b.id}", """{"parentId":"${a.id}"}""")
        assertEquals(200, moved.status)
        assertEquals(a.id, read<Folder>(moved).parentId)
        for (target in listOf(a.id, aChild.id, b.id)) {
            assertEquals(409, premium.patch("/api/folders/${a.id}", """{"parentId":"$target"}""").status, target.toString())
        }
        assertEquals(403, premium2.patch("/api/folders/${aChild.id}", """{"parentId":"$root"}""").status)
        clock.advance(Duration.ofSeconds(1))
        val before = folderRow(aChild.id)
        val stayPut = premium2.patch("/api/folders/${aChild.id}", """{"parentId":"${a.id}"}""")
        assertEquals(403, stayPut.status, "a move to the parent it already has needs the same right")
        assertEquals(200, premium.patch("/api/folders/${aChild.id}", """{"parentId":"${a.id}"}""").status)
        assertEquals(before, folderRow(aChild.id), "nothing is written")
        assertEquals(403, owner.patch("/api/folders/$root", """{"parentId":"${a.id}"}""").status)
        assertEquals(404, premium.patch("/api/folders/${aChild.id}", """{"parentId":"00000000-0000-4000-8000-00000000fffe"}""").status)
        assertEquals(400, premium.patch("/api/folders/${aChild.id}", "{}", RequestCheck.INVALID).status)
    }

    @Test
    fun `two moves at once can't make a cycle`() {
        repeat(5) {
            val a = createFolder(owner, unique("Race A"))
            val b = createFolder(owner, unique("Race B"))
            val moves = listOf(a to b, b to a).map { (from, to) ->
                inBackground { owner.patch("/api/folders/${from.id}", """{"parentId":"${to.id}"}""").status }
            }
            assertEquals(listOf(200, 409), moves.map { it.get() }.sorted())
        }
    }

    @Test
    fun `delete - only empty folders, unless recursive`() {
        val empty = createFolder(premium, unique("Empty"))
        assertEquals(403, premium2.delete("/api/folders/${empty.id}").status)
        assertEquals(204, premium.delete("/api/folders/${empty.id}").status)
        assertEquals(404, premium.delete("/api/folders/${empty.id}").status)

        val parent = createFolder(premium, unique("Parent"))
        createFolder(premium, unique("Child"), parent.id)
        val withChild = premium.delete("/api/folders/${parent.id}")
        assertEquals(409, withChild.status)
        assertEquals("conflict", withChild.errorCode())
        assertEquals("This folder isn't empty. Move or delete what's in it first.", message(withChild), "no pointer to a delete the web doesn't have")

        val withFile = createFolder(premium, unique("With file"))
        uploadFile(premium, withFile.id, "a.jpg")
        assertEquals(409, premium.delete("/api/folders/${withFile.id}").status)
        assertEquals(403, owner.delete("/api/folders/$root").status)
        assertEquals(409, premium.delete("/api/folders/${parent.id}?recursive=false").status, "false is the plain delete")
        assertEquals(400, premium.delete("/api/folders/${parent.id}?recursive=yes", RequestCheck.INVALID).status)
        assertEquals(400, premium.delete("/api/folders/${parent.id}?recursive=true&recursive=true", RequestCheck.INVALID).status)
        assertEquals(400, premium.delete("/api/folders/${parent.id}?recursive=%C3%28", RequestCheck.INVALID).status, "not UTF-8")
        assertEquals(400, premium.delete("/api/folders/${parent.id}?x=%C3%28", RequestCheck.INVALID).status, "not UTF-8, in a parameter the route doesn't read")
        assertEquals(1, count("select 1 from folders where id = :id", "id" to parent.id))
    }

    @Test
    fun `a file still uploading keeps a folder from being deleted as empty`() {
        val folder = createFolder(premium, unique("Uploading"))
        val theirs = startUpload(premium2, folder.id, "big.mp4", mime = AcceptedMime.MP4)
        val busy = premium.delete("/api/folders/${folder.id}")
        assertEquals(409, busy.status)
        assertTrue("still uploading" in message(busy))
        assertEquals(1, count("select 1 from uploads where id = :id", "id" to theirs.upload.id))

        clock.advance(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS))
        assertEquals(204, premium.delete("/api/folders/${folder.id}").status, "an expired one doesn't")
    }

    @Test
    fun `an empty folder's delete drops the uploads the deleter may delete, and reclaims one whose complete was asked`() {
        val own = createFolder(premium, unique("Own upload"))
        val mine = startUpload(premium, own.id, "big.mp4", mime = AcceptedMime.MP4)
        assertEquals(204, premium.delete("/api/folders/${own.id}").status)
        assertEquals(0, count("select 1 from uploads where id = :id", "id" to mine.upload.id))

        val shared = createFolder(premium, unique("Owner drops"))
        val theirs = startUpload(premium2, shared.id, "big.mp4", mime = AcceptedMime.MP4)
        val blobId = loseCompleteAnswer(premium2, theirs.upload.id)
        val refused = premium.delete("/api/folders/${shared.id}")
        assertEquals(409, refused.status, "the folder's creator may not drop someone else's upload")
        assertEquals("Someone is still uploading a file into this folder. Try again when it's done.", message(refused))
        assertEquals(204, owner.delete("/api/folders/${shared.id}").status)
        assertFalse(store.blobs.containsKey(blobId), "the blob its lost complete filed is found and deleted")
        assertEquals(0, count("select 1 from upload_reclaims"))
    }

    @Test
    fun `deleting an empty folder finds the blob of an expired upload whose complete answer was lost`() {
        val folder = createFolder(premium, unique("Lost and expired"))
        val started = startUpload(premium, folder.id, "big.mp4", mime = AcceptedMime.MP4)
        val blobId = loseCompleteAnswer(premium, started.upload.id)
        clock.advance(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS))
        assertEquals(204, premium.delete("/api/folders/${folder.id}").status)
        assertFalse(store.blobs.containsKey(blobId), "the store's blob is found and deleted")
        assertEquals(0, count("select 1 from upload_reclaims"))
        assertEquals(0, count("select 1 from blob_deletions"))
    }

    @Test
    fun `a recursive delete drops others' uploads only for someone who may delete their files`() {
        val top = createFolder(premium, unique("Shared upload"))
        val inner = createFolder(premium, unique("Inner upload"), top.id)
        val theirs = startUpload(premium2, inner.id, "big.mp4", mime = AcceptedMime.MP4)
        val refused = premium.delete("/api/folders/${top.id}?recursive=true")
        assertEquals(403, refused.status)
        assertTrue("uploading" in message(refused))
        assertEquals(2, count("select 1 from folders where id in (:a, :b)", "a" to top.id, "b" to inner.id))

        assertEquals(204, owner.delete("/api/folders/${top.id}?recursive=true").status)
        store.completions[theirs.upload.id.toString()] = blobInfo(AcceptedMime.MP4, 1000)
        assertEquals(404, premium2.post("/api/uploads/${theirs.upload.id}/complete").status)
    }

    @Test
    fun `a recursive delete removes the tree and its files, and deletes their blobs`() {
        val top = createFolder(premium, unique("Top"))
        val middle = createFolder(premium, unique("Middle"), top.id)
        val bottom = createFolder(premium, unique("Bottom"), middle.id)
        val files = listOf(
            uploadFile(premium, top.id, "1.jpg"),
            uploadFile(premium, bottom.id, "2.mp4", blobInfo(AcceptedMime.MP4)),
        )
        startUpload(premium, bottom.id, "later.jpg", 10)

        assertEquals(204, premium.delete("/api/folders/${top.id}?recursive=true").status)
        val ids = listOf(top.id, middle.id, bottom.id).map { it.toString() }.toTypedArray()
        assertEquals(0, count("select 1 from folders where id = any(cast(:ids as uuid[]))", "ids" to ids))
        assertEquals(0, count("select 1 from assets where folder_id = any(cast(:ids as uuid[]))", "ids" to ids))
        assertEquals(0, count("select 1 from uploads where folder_id = any(cast(:ids as uuid[]))", "ids" to ids))
        for (file in files) {
            assertTrue("delete ${file.blobId}" in store.calls)
            assertFalse(store.blobs.containsKey(file.blobId))
        }
        assertEquals(0, count("select 1 from blob_deletions"))
    }

    @Test
    fun `a recursive delete needs the right to delete everything inside`() {
        val top = createFolder(premium, unique("Shared"))
        val inner = createFolder(premium, unique("Inner"), top.id)
        val theirs = uploadFile(premium2, inner.id, "theirs.jpg")
        assertEquals(403, premium.delete("/api/folders/${top.id}?recursive=true").status)
        assertEquals(1, count("select 1 from assets where id = :id", "id" to theirs.assetId))
        assertEquals(2, count("select 1 from folders where id in (:a, :b)", "a" to top.id, "b" to inner.id))

        val theirFolder = createFolder(premium2, unique("Theirs"), top.id)
        assertEquals(204, premium2.delete("/api/assets/${theirs.assetId}").status)
        assertEquals(403, premium.delete("/api/folders/${top.id}?recursive=true").status, "a subfolder someone else made")
        assertEquals(204, premium2.delete("/api/folders/${theirFolder.id}").status)
        assertEquals(204, premium.delete("/api/folders/${top.id}?recursive=true").status)
    }

    @Test
    fun `the owner can delete any tree, and with the PC off the blobs wait in the queue`() {
        val top = createFolder(premium, unique("Owner deletes"))
        val file = uploadFile(premium2, top.id, "x.jpg")
        store.down = true
        assertEquals(204, owner.delete("/api/folders/${top.id}?recursive=true").status)
        val queued = jdbc.sql("select attempts, last_error from blob_deletions where blob_id = :id")
            .param("id", file.blobId)
            .query { rs, _ -> rs.getInt("attempts") to rs.getString("last_error") }
            .single()
        assertEquals(1, queued.first)
        assertTrue(!queued.second.isNullOrEmpty())
        assertTrue(store.blobs.containsKey(file.blobId))
    }

    @Test
    fun `with the PC off, a recursive delete asks once and queues the rest`() {
        val top = createFolder(owner, unique("Off"))
        val files = (0 until 5).map { uploadFile(owner, top.id, "$it.jpg") }
        store.down = true
        val deletesBefore = store.callsTo("delete").size
        assertEquals(204, owner.delete("/api/folders/${top.id}?recursive=true").status)
        assertEquals(deletesBefore + 1, store.callsTo("delete").size)
        val attempts = jdbc.sql("select attempts from blob_deletions where blob_id = any(cast(:ids as text[])) order by attempts desc")
            .param("ids", files.map { it.blobId }.toTypedArray())
            .query(Int::class.java)
            .list()
        assertEquals(listOf(1, 0, 0, 0, 0), attempts)
    }

    @Test
    fun `while the store answers quickly, a recursive delete deletes every blob`() {
        val top = createFolder(owner, unique("Many"))
        val files = (0 until 25).map { uploadFile(owner, top.id, "$it.jpg") }
        assertEquals(204, owner.delete("/api/folders/${top.id}?recursive=true").status)
        for (file in files) {
            assertFalse(store.blobs.containsKey(file.blobId))
        }
        assertEquals(0, count("select 1 from blob_deletions"))
    }

    @Test
    fun `a recursive delete finds the blob of an upload whose complete answer was lost`() {
        val top = createFolder(premium, unique("Lost"))
        val started = startUpload(premium, top.id, "big.mp4", mime = AcceptedMime.MP4)
        val blobId = loseCompleteAnswer(premium, started.upload.id)
        assertTrue(store.blobs.containsKey(blobId))

        assertEquals(204, premium.delete("/api/folders/${top.id}?recursive=true").status)
        assertFalse(store.blobs.containsKey(blobId))
        assertEquals(0, count("select 1 from upload_reclaims"))
        assertEquals(0, count("select 1 from blob_deletions"))
    }

    @Test
    fun `a recursive delete waits for a complete that is starting, then finds its blob`() {
        val top = createFolder(premium, unique("Starting"))
        val started = startUpload(premium, top.id, "big.mp4", mime = AcceptedMime.MP4)
        val info = blobInfo(AcceptedMime.MP4, 1000)
        store.completions[started.upload.id.toString()] = info
        store.blobs[info.blobId] = info
        sideConnection().use { completer ->
            completer.run("update uploads set complete_requested_at = now() where id = ?", started.upload.id)
            val deleted = inBackground { premium.delete("/api/folders/${top.id}?recursive=true") }
            untilSomeoneWaits()
            completer.commit()
            assertEquals(204, deleted.get().status)
            assertFalse(store.blobs.containsKey(info.blobId))
        }
    }

    @Test
    fun `a store refusal counts an attempt but doesn't stop the others`() {
        val top = createFolder(owner, unique("Refusal"))
        val first = uploadFile(owner, top.id, "1.jpg")
        val second = uploadFile(owner, top.id, "2.jpg")
        store.deleteErrors[first.blobId] = storeError(500, ErrorCode.INTERNAL)
        assertEquals(204, owner.delete("/api/folders/${top.id}?recursive=true").status)
        assertFalse(store.blobs.containsKey(second.blobId))
        val queued = jdbc.sql("select blob_id, attempts from blob_deletions where blob_id in (:a, :b)")
            .param("a", first.blobId)
            .param("b", second.blobId)
            .query { rs, _ -> rs.getString("blob_id") to rs.getInt("attempts") }
            .list()
        assertEquals(listOf(first.blobId to 1), queued)
    }

    @Test
    fun `bad ids are refused before anything is looked up`() {
        assertEquals(400, premium.patch("/api/folders/not-a-uuid", """{"name":"x"}""", RequestCheck.INVALID).status)
        assertEquals(400, premium.delete("/api/folders/not-a-uuid", RequestCheck.INVALID).status)
        assertEquals(400, premium.post("/api/folders", """{"parentId":"1","name":"x"}""", RequestCheck.INVALID).status)
    }
}
