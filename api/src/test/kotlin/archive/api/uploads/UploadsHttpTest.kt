package archive.api.uploads

import archive.api.contract.AcceptedMime
import archive.api.contract.Asset
import archive.api.contract.AssetKind
import archive.api.contract.CapturedOnSource
import archive.api.contract.DerivativeState
import archive.api.contract.ErrorCode
import archive.api.contract.PartialDate
import archive.api.contract.UploadGrantResponse
import archive.api.contract.UploadLimits
import archive.api.contract.UploadStatus
import archive.api.contract.Visibility
import archive.api.grants.GrantRequest
import archive.api.testing.MetadataHttpTest
import archive.api.testing.blobInfo
import archive.api.testing.connectTimedOut
import archive.api.testing.newBlobId
import archive.api.testing.storeError
import archive.api.testing.timedOut
import archive.api.storeclient.StoreRequestException
import archive.api.testing.TestAccounts
import archive.openapi.RequestCheck
import archive.openapi.SpecResponse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestPropertySource(properties = ["archive.test.app=uploads", "ARCHIVE_MAX_FILE_BYTES=10000"])
class UploadsHttpTest : MetadataHttpTest() {
    private lateinit var folderId: UUID

    @BeforeEach
    fun folder() {
        folderId = createFolder(owner, unique("Drop")).id
    }

    private fun start(
        name: String = "photo.jpg",
        size: Long = 1000,
        mime: AcceptedMime = AcceptedMime.JPEG,
        folder: UUID = folderId,
    ): UploadGrantResponse = startUpload(premium, folder, name, size, mime)

    private data class UploadRow(val status: UploadStatus, val assetId: UUID?, val expiresAt: Instant)

    private fun uploadRow(id: UUID): UploadRow? =
        jdbc.sql("select status, asset_id, expires_at from uploads where id = :id")
            .param("id", id)
            .query { rs, _ ->
                UploadRow(
                    UploadStatus.entries.first { it.wire == rs.getString("status") },
                    rs.getObject("asset_id", UUID::class.java),
                    rs.getObject("expires_at", OffsetDateTime::class.java).toInstant(),
                )
            }
            .optional()
            .orElse(null)

    private fun queued(blobId: String) = count("select 1 from blob_deletions where blob_id = :id", "id" to blobId) > 0

    private fun reclaims(): List<Pair<UUID, Int>> =
        jdbc.sql("select upload_id, attempts from upload_reclaims")
            .query { rs, _ -> rs.getObject("upload_id", UUID::class.java) to rs.getInt("attempts") }
            .list()

    private fun complete(uploadId: UUID, caller: Caller = premium): SpecResponse = caller.post("/api/uploads/$uploadId/complete")

    private fun assetsWithBlob(blobId: String) = count("select 1 from assets where blob_id = :id", "id" to blobId)

    /** A complete the store carries out, but whose answer never reaches the api. */
    private fun loseCompleteAnswer(uploadId: UUID): String {
        val info = blobInfo(size = 1000)
        store.completions[uploadId.toString()] = info
        store.beforeComplete = {
            store.beforeComplete = null
            store.blobs[info.blobId] = info
            throw StoreRequestException("The store did not answer.", null, null)
        }
        assertEquals(503, complete(uploadId).status)
        assertTrue(store.blobs.containsKey(info.blobId))
        return info.blobId
    }

    /** A blob deletion left in the queue while the PC was off. */
    private fun queueDeletion(): String {
        val file = uploadFile(premium, folderId, "queued.jpg")
        store.down = true
        assertEquals(204, premium.delete("/api/assets/${file.assetId}").status)
        store.down = false
        assertTrue(queued(file.blobId))
        return file.blobId
    }

    @Test
    fun `starting an upload records it and grants exactly that upload`() {
        val started = start("IMG_1.HEIC", 4321, AcceptedMime.HEIC)
        assertEquals(UploadStatus.PENDING, started.upload.status)
        assertEquals(4321, started.upload.size)
        assertEquals(folderId, started.upload.folderId)
        assertEquals(store.publicUrl, started.storeUrl)
        assertEquals(UploadLimits.CHUNK_BYTES, started.chunkBytes)
        assertEquals(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS), Duration.between(started.upload.createdAt, started.upload.expiresAt))
        assertEquals(GrantRequest.Upload(TestAccounts.PREMIUM.sub, started.upload.id, folderId, 4321, AcceptedMime.HEIC), grants.last())
    }

    @Test
    fun `refuses files over the cap, types Archive doesn't take, and folders out of reach`() {
        fun body(size: Long, mime: String = "video/mp4", name: String = "big.mp4", folder: UUID = folderId) =
            """{"folderId":"$folder","name":"$name","size":$size,"mime":"$mime"}"""
        val big = premium.post("/api/uploads", body(10_001))
        assertEquals(413, big.status)
        assertEquals("payload_too_large", big.errorCode())
        assertEquals("Files can be at most 9.8 KB.", message(big))
        assertEquals(201, premium.post("/api/uploads", body(10_000)).status)
        for (mime in listOf("text/html", "image/svg+xml", "application/zip", "application/x-msdownload")) {
            val answer = premium.post("/api/uploads", body(10, mime), RequestCheck.INVALID)
            assertEquals(415, answer.status, mime)
            assertEquals("unsupported_type", answer.errorCode())
            assertEquals("This type of file isn't accepted.", message(answer))
        }
        assertEquals(400, premium.post("/api/uploads", body(0), RequestCheck.INVALID).status)
        assertEquals(400, premium.post("/api/uploads", body(10, name = "../x.mp4"), RequestCheck.INVALID).status)
        for (visibility in listOf(Visibility.PRIVATE, Visibility.SHARED)) {
            val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
            assertEquals(404, premium.post("/api/uploads", body(10, folder = hidden)).status, visibility.wire)
        }
        assertEquals(403, member.post("/api/uploads", body(10)).status)
    }

    @Test
    fun `the upload body is read as strictly as the spec reads it`() {
        for (bad in listOf(
            """{"folderId":"$folderId","name":"a.jpg","size":"10","mime":"image/jpeg"}""",
            """{"folderId":"$folderId","name":"a.jpg","size":10.5,"mime":"image/jpeg"}""",
            """{"folderId":"$folderId","name":"a.jpg","size":10,"mime":"image/jpeg","extra":1}""",
            """{"folderId":"$folderId","name":"a.jpg","size":10}""",
            """{"folderId":"$folderId","name":"a.jpg","name":"b.jpg","size":10,"mime":"image/jpeg"}""",
            """{"folderId":"$folderId","name":"a.jpg","size":10,"mime":5}""",
            """[1]""",
            "null",
            "\"x\"",
            "5",
        )) {
            val answer = premium.post("/api/uploads", bad, RequestCheck.INVALID)
            assertEquals(400, answer.status, bad)
            assertEquals("invalid_request", answer.errorCode())
        }
    }

    @Test
    fun `complete files the asset with the store's sniffed type, size and date`() {
        val started = start("clip.mov", 5000, AcceptedMime.QUICKTIME)
        val info = blobInfo(AcceptedMime.MP4, 5000, PartialDate(2019, 12, 31), DerivativeState.PENDING)
        store.completions[started.upload.id.toString()] = info
        clock.advance(Duration.ofMinutes(1))
        val answer = complete(started.upload.id)
        assertEquals(201, answer.status, answer.toString())
        val asset = read<Asset>(answer)
        assertEquals("clip.mov", asset.name)
        assertEquals(AcceptedMime.MP4, asset.mime)
        assertEquals(AssetKind.VIDEO, asset.kind)
        assertEquals(5000, asset.size)
        assertEquals(PartialDate(2019, 12, 31), asset.capturedOn)
        assertEquals(CapturedOnSource.FILE, asset.capturedOnSource)
        assertEquals(DerivativeState.PENDING, asset.derivative)
        assertEquals(clock.instant(), asset.uploadedAt)
        assertEquals(TestAccounts.PREMIUM.email, asset.uploaderEmail)
        val row = uploadRow(started.upload.id)
        assertEquals(Triple(UploadStatus.COMPLETED, asset.id, started.upload.expiresAt), row?.let { Triple(it.status, it.assetId, it.expiresAt) })
        assertEquals(GrantRequest.Complete(TestAccounts.PREMIUM.sub, started.upload.id), grants.last())

        store.blobs[info.blobId] = info.copy(derivative = DerivativeState.READY)
        val retry = complete(started.upload.id)
        assertEquals(201, retry.status)
        val retried = read<Asset>(retry)
        assertEquals(asset.id, retried.id)
        assertEquals(DerivativeState.READY, retried.derivative)
        assertEquals(1, assetsWithBlob(info.blobId))
        assertEquals(
            listOf(Duration.ofSeconds(30), Duration.ofSeconds(3)),
            store.timeoutsOf("complete ${started.upload.id}"),
            "complete waits 30 s for the store; a finished upload's retry 3 s",
        )
    }

    @Test
    fun `with the PC off, complete answers 503 and the upload can be finished later`() {
        val started = start()
        store.completions[started.upload.id.toString()] = blobInfo(size = 1000)
        store.down = true
        val off = complete(started.upload.id)
        assertEquals(503, off.status)
        assertEquals("store_unavailable", off.errorCode())
        assertEquals(UploadStatus.PENDING, uploadRow(started.upload.id)?.status)
        store.down = false
        store.tunnelOnly = true
        assertEquals(503, complete(started.upload.id).status, "the tunnel answering for an off PC is the same as no answer")
        store.tunnelOnly = false
        assertEquals(201, complete(started.upload.id).status)
    }

    @Test
    fun `store refusals come through with their meaning, at the status the spec gives each code`() {
        val cases = listOf(
            Triple(storeError(415, ErrorCode.UNSUPPORTED_TYPE, "That isn't a photo."), 415, "unsupported_type"),
            Triple(storeError(507, ErrorCode.QUOTA_EXCEEDED, "Full."), 507, "quota_exceeded"),
            Triple(storeError(413, ErrorCode.PAYLOAD_TOO_LARGE, "Too big."), 413, "payload_too_large"),
            Triple(storeError(409, ErrorCode.CONFLICT, "Not all bytes yet."), 409, "conflict"),
            Triple(storeError(400, ErrorCode.UNSUPPORTED_TYPE), 415, "unsupported_type"),
            Triple(storeError(500, ErrorCode.QUOTA_EXCEEDED), 507, "quota_exceeded"),
            Triple(storeError(400, ErrorCode.PAYLOAD_TOO_LARGE), 413, "payload_too_large"),
            Triple(storeError(422, ErrorCode.CONFLICT), 409, "conflict"),
            Triple(storeError(404, ErrorCode.NOT_FOUND), 409, "conflict"),
            Triple(storeError(401, ErrorCode.GRANT_REFUSED), 502, "store_unavailable"),
            Triple(storeError(500, ErrorCode.INTERNAL), 502, "store_unavailable"),
            Triple(StoreRequestException("The store answered 502.", 502, null), 503, "store_unavailable"),
            Triple(StoreRequestException("The store's answer was not understood.", 200, null), 502, "store_unavailable"),
        )
        for ((error, status, code) in cases) {
            val started = start()
            store.completeErrors[started.upload.id.toString()] = error
            val answer = complete(started.upload.id)
            assertEquals(status, answer.status, "${error.status} ${error.code}")
            assertEquals(code, answer.errorCode())
            assertEquals(UploadStatus.PENDING, uploadRow(started.upload.id)?.status)
        }
        val refused = start()
        store.completeErrors[refused.upload.id.toString()] = storeError(415, ErrorCode.UNSUPPORTED_TYPE, "That isn't a photo.")
        assertEquals("That isn't a photo.", message(complete(refused.upload.id)), "the store's own sentence")
        val unreadable = start()
        store.completeErrors[unreadable.upload.id.toString()] = StoreRequestException("The store's answer was not understood.", 200, null)
        assertEquals("Your PC's answer couldn't be used. Try again.", message(complete(unreadable.upload.id)), "the PC did answer")
    }

    @Test
    fun `a store sentence with a path, an address, a name or a figure of room never reaches the browser`() {
        val marker = "leakcheck" + UUID.randomUUID().toString().replace("-", "")
        val plain = mapOf(
            ErrorCode.UNSUPPORTED_TYPE to "Only H.264 and HEVC video is accepted; this one is vp09.",
            ErrorCode.PAYLOAD_TOO_LARGE to "This file is 6.5 GB; the limit is 5 GB per file.",
            ErrorCode.CONFLICT to "The upload has 5 of 10 bytes.",
        )
        val status = mapOf(ErrorCode.UNSUPPORTED_TYPE to 415, ErrorCode.PAYLOAD_TOO_LARGE to 413, ErrorCode.CONFLICT to 409, ErrorCode.QUOTA_EXCEEDED to 507)
        fun sent(code: ErrorCode, storeMessage: String): String {
            val started = start()
            store.completeErrors[started.upload.id.toString()] = storeError(status.getValue(code), code, storeMessage)
            val answer = complete(started.upload.id)
            assertEquals(status.getValue(code), answer.status, storeMessage)
            assertEquals(code.wire, answer.errorCode())
            return message(answer)
        }
        for ((code, sentence) in plain) {
            assertEquals(sentence, sent(code, sentence), "plain words come through")
        }
        val leaky = listOf(
            "Can't read ${"/"}srv/$marker/blobs/x.",
            "Can't read ${"D"}:\\$marker\\x",
            "Refused by $marker@pc",
            "Refused by 203.0.113.5 for $marker",
            "Refused by $marker.example.net",
            "java.nio.file.AccessDeniedException $marker",
            "Made with Lavf63.16.100 $marker",
            "Refused <$marker>",
        )
        for (code in status.keys) {
            for (leak in leaky) {
                val answer = sent(code, leak)
                assertFalse(marker in answer, "$code: $answer")
                assertNotEquals(leak, answer)
            }
        }
        assertEquals(
            "Your PC doesn't have room for this file right now.",
            sent(ErrorCode.QUOTA_EXCEEDED, "The archive has 17 KB free of 39 KB; this file needs 19 KB."),
            "no room: never the store's figures",
        )
    }

    @Test
    fun `a store answer that doesn't match the upload is refused and its blob deleted`() {
        val started = start(size = 1000)
        val info = blobInfo(size = 999)
        store.completions[started.upload.id.toString()] = info
        assertEquals(502, complete(started.upload.id).status)
        assertEquals(UploadStatus.CANCELLED, uploadRow(started.upload.id)?.status)
        assertFalse(store.blobs.containsKey(info.blobId))
        assertFalse(queued(info.blobId))

        val wrongKind = start(size = 1000)
        store.completions[wrongKind.upload.id.toString()] = blobInfo(AcceptedMime.MP3, 1000)
        assertEquals(502, complete(wrongKind.upload.id).status)
    }

    @Test
    fun `in the MP4 family the store's kind wins - an audio-only mp4 sent as video is filed as audio`() {
        val started = start("voice memo.mp4", 1000, AcceptedMime.MP4)
        store.completions[started.upload.id.toString()] = blobInfo(AcceptedMime.M4A, 1000)
        val answer = complete(started.upload.id)
        assertEquals(201, answer.status, answer.toString())
        val asset = read<Asset>(answer)
        assertEquals(AssetKind.AUDIO, asset.kind)
        assertEquals(AcceptedMime.M4A, asset.mime)

        val adts = start("song.mp4", 1000, AcceptedMime.MP4)
        store.completions[adts.upload.id.toString()] = blobInfo(AcceptedMime.AAC, 1000)
        assertEquals(502, complete(adts.upload.id).status, "ADTS AAC isn't in the MP4 family")
    }

    @Test
    fun `a store answer naming a blob another file uses never deletes or reuses it`() {
        val first = start()
        val used = blobInfo(size = 1000)
        store.completions[first.upload.id.toString()] = used
        assertEquals(201, complete(first.upload.id).status)

        val mismatched = start(size = 2000)
        store.completions[mismatched.upload.id.toString()] = used
        assertEquals(502, complete(mismatched.upload.id).status)
        val reused = start(size = 1000)
        store.completions[reused.upload.id.toString()] = used
        assertEquals(502, complete(reused.upload.id).status)
        assertEquals(UploadStatus.PENDING, uploadRow(reused.upload.id)?.status)

        assertTrue(store.blobs.containsKey(used.blobId))
        assertEquals(0, store.callsTo("delete ${used.blobId}").size)
        assertFalse(queued(used.blobId))
    }

    @Test
    fun `a cancel or folder delete while the store finishes leaves no asset and no blob`() {
        val cancelled = start()
        val first = blobInfo(size = 1000)
        store.completions[cancelled.upload.id.toString()] = first
        store.beforeComplete = { jdbc.sql("update uploads set status = 'cancelled' where id = :id").param("id", cancelled.upload.id).update() }
        assertEquals(409, complete(cancelled.upload.id).status)
        assertFalse(store.blobs.containsKey(first.blobId))

        val shortLived = createFolder(premium, unique("Short-lived"), folderId).id
        val orphan = start(folder = shortLived)
        val second = blobInfo(size = 1000)
        store.completions[orphan.upload.id.toString()] = second
        store.beforeComplete = { jdbc.sql("delete from folders where id = :id").param("id", shortLived).update() }
        assertEquals(404, complete(orphan.upload.id).status)
        assertFalse(store.blobs.containsKey(second.blobId))
        assertEquals(0, assetsWithBlob(second.blobId))
    }

    @Test
    fun `a complete that reaches the store just before its record expires is still filed`() {
        val started = start()
        val info = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = info
        clock.advance(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS - 5))
        store.beforeComplete = {
            store.beforeComplete = null
            clock.advance(UploadService.STORE_COMPLETE_TIMEOUT)
            startUpload(premium, folderId, "next.jpg", 10)
        }
        val answer = complete(started.upload.id)
        assertEquals(201, answer.status, answer.toString())
        assertEquals(1, assetsWithBlob(info.blobId))
        assertTrue(store.blobs.containsKey(info.blobId))
        assertEquals(emptyList(), reclaims())
    }

    @Test
    fun `renew slides the expiry and grants again, only for the uploader's pending uploads`() {
        val started = start()
        clock.advance(Duration.ofHours(1))
        val renewed = premium.post("/api/uploads/${started.upload.id}/grant")
        assertEquals(200, renewed.status)
        val body = read<UploadGrantResponse>(renewed)
        assertEquals(clock.instant().plusSeconds(UploadLimits.RECORD_TTL_SECONDS), body.upload.expiresAt)
        assertNotEquals(started.grant, body.grant)
        assertEquals(404, premium2.post("/api/uploads/${started.upload.id}/grant").status)
        assertEquals(404, complete(started.upload.id, premium2).status)
        assertEquals(404, premium2.delete("/api/uploads/${started.upload.id}").status)

        clock.advance(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS))
        assertEquals(409, premium.post("/api/uploads/${started.upload.id}/grant").status)
        assertEquals(409, complete(started.upload.id).status)
        start()
        assertNull(uploadRow(started.upload.id), "a new upload clears the account's expired ones")
    }

    @Test
    fun `cancel is idempotent and can't undo a finished upload`() {
        val started = start()
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertEquals(UploadStatus.CANCELLED, uploadRow(started.upload.id)?.status)
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertEquals(409, complete(started.upload.id).status)
        assertEquals(409, premium.post("/api/uploads/${started.upload.id}/grant").status)

        val done = start()
        store.completions[done.upload.id.toString()] = blobInfo(size = 1000)
        assertEquals(201, complete(done.upload.id).status)
        assertEquals(409, premium.delete("/api/uploads/${done.upload.id}").status)
    }

    @Test
    fun `after its file is deleted, a finished upload stays finished`() {
        val started = start()
        store.completions[started.upload.id.toString()] = blobInfo(size = 1000)
        val asset = read<Asset>(complete(started.upload.id))
        assertEquals(204, premium.delete("/api/assets/${asset.id}").status)
        assertEquals(409, complete(started.upload.id).status)
        assertEquals(0, count("select 1 from assets where id = :id", "id" to asset.id))
    }

    @Test
    fun `a complete whose answer was lost, then a cancel - the store's blob is deleted`() {
        val started = start()
        val blobId = loseCompleteAnswer(started.upload.id)
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertFalse(store.blobs.containsKey(blobId))
        assertEquals(emptyList(), reclaims())
        assertFalse(queued(blobId))
        assertEquals(UploadStatus.CANCELLED, uploadRow(started.upload.id)?.status)
    }

    @Test
    fun `a complete the api failed to file, then a cancel - the store's blob is deleted`() {
        val started = start()
        val info = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = info
        store.beforeComplete = {
            store.beforeComplete = null
            jdbc.sql("alter table assets add constraint refuse_for_test check (false) not valid").update()
        }
        try {
            val failed = complete(started.upload.id)
            assertEquals(500, failed.status)
            assertEquals("""{"error":{"code":"internal","message":"Something went wrong."}}""", failed.text, "nothing of the database's own error")
        } finally {
            jdbc.sql("alter table assets drop constraint refuse_for_test").update()
        }
        assertTrue(store.blobs.containsKey(info.blobId))
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertFalse(store.blobs.containsKey(info.blobId))
    }

    @Test
    fun `a complete whose answer was lost, then expiry - the next upload start finds and deletes the blob`() {
        val started = start()
        val blobId = loseCompleteAnswer(started.upload.id)
        clock.advance(Duration.ofSeconds(UploadLimits.RECORD_TTL_SECONDS))
        startUpload(premium2, folderId, "next.jpg", 10)
        assertFalse(store.blobs.containsKey(blobId))
        assertNull(uploadRow(started.upload.id))
        assertEquals(emptyList(), reclaims())
    }

    @Test
    fun `with the PC off, a cancel queues the search for the blob, and the next answer finishes it`() {
        val file = uploadFile(premium, folderId, "viewed.jpg")
        val started = start()
        val blobId = loseCompleteAnswer(started.upload.id)
        store.down = true
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertEquals(listOf(started.upload.id to 1), reclaims())
        store.down = false
        assertEquals(200, premium.post("/api/assets/${file.assetId}/view").status)
        assertFalse(store.blobs.containsKey(blobId))
        assertEquals(emptyList(), reclaims())
        val (complete, catchUp) = Duration.ofSeconds(30) to Duration.ofSeconds(3)
        assertEquals(listOf(complete, catchUp, catchUp), store.timeoutsOf("complete ${started.upload.id}"))
        assertEquals(listOf(catchUp), store.timeoutsOf("delete $blobId"))
    }

    @Test
    fun `a search the store answers with 'nothing filed' ends, and a refusal keeps it`() {
        val partial = start()
        store.completeErrors[partial.upload.id.toString()] = storeError(409, ErrorCode.CONFLICT, "Not all bytes yet.")
        assertEquals(409, complete(partial.upload.id).status)
        assertEquals(204, premium.delete("/api/uploads/${partial.upload.id}").status)
        assertEquals(emptyList(), reclaims())

        val broken = start()
        store.completeErrors[broken.upload.id.toString()] = storeError(500, ErrorCode.INTERNAL)
        assertEquals(502, complete(broken.upload.id).status)
        assertEquals(204, premium.delete("/api/uploads/${broken.upload.id}").status)
        assertEquals(listOf(broken.upload.id to 1), reclaims())
        assertEquals(0, count("select 1 from blob_deletions"))
        jdbc.sql("delete from upload_reclaims").update()

        val unrouted = start()
        store.completeErrors[unrouted.upload.id.toString()] = storeError(404, ErrorCode.NO_ROUTE, "Not found.")
        assertEquals(502, complete(unrouted.upload.id).status)
        assertEquals(204, premium.delete("/api/uploads/${unrouted.upload.id}").status)
        assertEquals(listOf(unrouted.upload.id to 1), reclaims(), "a store without the route hasn't said nothing was filed")
    }

    @Test
    fun `a cancel without a complete asks the store nothing`() {
        val started = start()
        val calls = store.calls.size
        assertEquals(204, premium.delete("/api/uploads/${started.upload.id}").status)
        assertEquals(calls, store.calls.size)
        assertEquals(emptyList(), reclaims())
    }

    @Test
    fun `every answer from the store catches up on queued deletions`() {
        val filed = start()
        store.completions[filed.upload.id.toString()] = blobInfo(size = 1000)
        var blobId = queueDeletion()
        assertEquals(201, complete(filed.upload.id).status)
        assertFalse(store.blobs.containsKey(blobId), "after a complete that files the asset")

        val refused = start()
        store.completeErrors[refused.upload.id.toString()] = storeError(415, ErrorCode.UNSUPPORTED_TYPE)
        blobId = queueDeletion()
        assertEquals(415, complete(refused.upload.id).status)
        assertFalse(store.blobs.containsKey(blobId), "after a complete the store refuses")

        blobId = queueDeletion()
        assertEquals(201, complete(filed.upload.id).status)
        assertFalse(store.blobs.containsKey(blobId), "after the retry of a finished upload")

        blobId = queueDeletion()
        start()
        assertFalse(store.blobs.containsKey(blobId), "before a new upload's bytes go to the store")
    }

    @Test
    fun `a store answer whose type doesn't match its kind is refused`() {
        val started = start(size = 1000, mime = AcceptedMime.MP4)
        val info = blobInfo(AcceptedMime.JPEG, 1000, kind = AssetKind.VIDEO)
        store.completions[started.upload.id.toString()] = info
        assertEquals(502, complete(started.upload.id).status)
        assertEquals(0, assetsWithBlob(info.blobId))
        assertFalse(store.blobs.containsKey(info.blobId))
    }

    @Test
    fun `two completes at once file one asset, and a second blob from the store is deleted`() {
        val started = start()
        val first = blobInfo(size = 1000)
        val second = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = first
        var inner: SpecResponse? = null
        store.beforeComplete = {
            store.beforeComplete = null
            store.completions[started.upload.id.toString()] = second
            inner = complete(started.upload.id)
        }
        val outer = complete(started.upload.id)
        assertEquals(201, outer.status)
        assertEquals(201, inner?.status)
        assertEquals(read<Asset>(outer).id, read<Asset>(inner!!).id)
        assertTrue(store.blobs.containsKey(second.blobId))
        assertFalse(store.blobs.containsKey(first.blobId))
        assertFalse(queued(first.blobId))
    }

    @Test
    fun `a finished upload's retry that names another blob keeps the asset and deletes that blob`() {
        val started = start()
        val first = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = first
        val asset = read<Asset>(complete(started.upload.id))
        val other = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = other
        val retry = complete(started.upload.id)
        assertEquals(201, retry.status)
        assertEquals(asset.id, read<Asset>(retry).id)
        assertTrue(store.blobs.containsKey(first.blobId))
        assertFalse(store.blobs.containsKey(other.blobId))
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `complete and renew check again that the uploader may still add to the folder`(visibility: Visibility) {
        val started = start()
        store.completions[started.upload.id.toString()] = blobInfo(size = 1000)
        val hidden = insertTierFolder(TestAccounts.OTHER_PREMIUM.sub, visibility)
        jdbc.sql("update uploads set folder_id = :folder where id = :id").param("folder", hidden).param("id", started.upload.id).update()
        val calls = store.calls.size
        assertEquals(404, complete(started.upload.id).status)
        assertEquals(404, premium.post("/api/uploads/${started.upload.id}/grant").status)
        assertEquals(calls, store.calls.size, "the store is never asked")
        assertEquals(UploadStatus.PENDING, uploadRow(started.upload.id)?.status)
    }

    @ParameterizedTest
    @EnumSource(Visibility::class, names = ["PRIVATE", "SHARED"])
    fun `a finished upload's retry doesn't show a file that has moved out of sight`(visibility: Visibility) {
        val started = start()
        store.completions[started.upload.id.toString()] = blobInfo(size = 1000)
        val asset = read<Asset>(complete(started.upload.id))
        val ownerOnly = insertTierFolder(TestAccounts.OWNER.sub, visibility)
        assertEquals(200, owner.patch("/api/assets/${asset.id}", """{"folderId":"$ownerOnly"}""").status)
        val retry = complete(started.upload.id)
        assertEquals(404, retry.status)
        assertFalse(asset.id.toString() in retry.text)
    }

    @Test
    fun `a cancel that commits while complete files the asset wins`() {
        val started = start()
        val info = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = info
        sideConnection().use { canceller ->
            var committed: CompletableFuture<Unit>? = null
            store.beforeComplete = {
                store.beforeComplete = null
                canceller.run("update uploads set status = 'cancelled' where id = ?", started.upload.id)
                committed = inBackground {
                    untilSomeoneWaits()
                    canceller.commit()
                }
            }
            val answer = complete(started.upload.id)
            committed?.get()
            assertEquals(409, answer.status, answer.toString())
            assertEquals(UploadStatus.CANCELLED, uploadRow(started.upload.id)?.status)
            assertEquals(0, assetsWithBlob(info.blobId))
            assertFalse(store.blobs.containsKey(info.blobId))
        }
    }

    @Test
    fun `a folder delete that runs while complete files the asset - complete answers 404, no deadlock`() {
        val racing = createFolder(premium, unique("Racing"), folderId).id
        val started = start(folder = racing)
        val info = blobInfo(size = 1000)
        store.completions[started.upload.id.toString()] = info
        sideConnection().use { deleter ->
            var deleted: CompletableFuture<Unit>? = null
            store.beforeComplete = {
                store.beforeComplete = null
                deleter.run("select id from folders where id = ? for update", racing)
                deleted = inBackground {
                    untilSomeoneWaits()
                    deleter.run("select id from uploads where folder_id = ? for update", racing)
                    deleter.run("delete from folders where id = ?", racing)
                    deleter.commit()
                }
            }
            val answer = complete(started.upload.id)
            deleted?.get()
            assertEquals(404, answer.status, answer.toString())
            assertFalse(store.blobs.containsKey(info.blobId))
        }
    }

    @Test
    fun `a blob id the api once queued, named again by the store, belongs to the new asset`() {
        val started = start()
        val info = blobInfo(size = 1000)
        jdbc.sql("insert into blob_deletions (blob_id) values (:id)").param("id", info.blobId).update()
        store.completions[started.upload.id.toString()] = info
        assertEquals(201, complete(started.upload.id).status)
        assertTrue(store.blobs.containsKey(info.blobId))
        assertEquals(0, store.callsTo("delete ${info.blobId}").size)
        assertFalse(queued(info.blobId))
    }

    @Test
    fun `a complete that finds the upload finished meanwhile answers with its file`() {
        val started = start()
        sideConnection().use { other ->
            other.run("select 1 from uploads where id = ? for update", started.upload.id)
            val answer = inBackground { complete(started.upload.id) }
            untilSomeoneWaits()
            val assetId = other.prepareStatement(
                """
                insert into assets (folder_id, blob_id, name, kind, mime, size, uploader_sub, uploader_email)
                values (?, ?, 'photo.jpg', 'image', 'image/jpeg', 1000, ?, ?) returning id
                """,
            ).use { statement ->
                statement.setObject(1, folderId)
                statement.setString(2, newBlobId())
                statement.setString(3, TestAccounts.PREMIUM.sub)
                statement.setString(4, TestAccounts.PREMIUM.email)
                statement.executeQuery().use { rows -> rows.next(); rows.getObject(1, UUID::class.java) }
            }
            other.run("update uploads set status = 'completed', completed_at = now(), asset_id = ? where id = ?", assetId, started.upload.id)
            other.commit()
            val result = answer.get()
            assertEquals(201, result.status, result.toString())
            assertEquals(assetId, read<Asset>(result).id)
        }
    }

    @Test
    fun `a complete that times out says the PC is slow, not off`() {
        val started = start()
        store.completeErrors[started.upload.id.toString()] = timedOut()
        val answer = complete(started.upload.id)
        assertEquals(503, answer.status)
        assertTrue("took too long" in message(answer))
        assertEquals(UploadStatus.PENDING, uploadRow(started.upload.id)?.status)

        val unreachable = start()
        store.completeErrors[unreachable.upload.id.toString()] = connectTimedOut()
        val off = complete(unreachable.upload.id)
        assertEquals(503, off.status)
        assertEquals("Your PC didn't answer. Try again when it's on.", message(off), "a connect timeout is a PC that isn't there")
    }
}
