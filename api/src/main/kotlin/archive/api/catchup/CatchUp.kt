package archive.api.catchup

import archive.api.contract.ErrorCode
import archive.api.contract.Folders
import archive.api.db.forDb
import archive.api.db.inTransaction
import archive.api.db.nowMillis
import archive.api.db.uuidArray
import archive.api.grants.GrantIssuer
import archive.api.grants.GrantRequest
import archive.api.storeclient.StoreClient
import archive.api.storeclient.StoreRequestException
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors

/** A store call's value, and whether the store answered: it succeeded, or refused with its own ApiError. */
data class StoreAnswer<T>(val answered: Boolean, val value: T?)

/**
 * Work the store still owes Postgres, done whenever the api is already
 * talking to the store, since nothing else runs it (no timer on Vercel).
 * BLOB: delete a blob queued in blob_deletions. UPLOAD: ask the store's
 * complete again for an upload in upload_reclaims and delete the blob it
 * names. Only an ApiError body counts as the store answering: a tunnel's
 * own page, or no answer, doesn't.
 */
@Component
class CatchUp(
    private val jdbc: JdbcClient,
    private val transactions: TransactionTemplate,
    private val store: StoreClient,
    private val grants: GrantIssuer,
    private val clock: Clock,
) {
    /** Each kind's queue table and key. */
    enum class Kind(val table: String, val key: String, val keyType: String) {
        BLOB("blob_deletions", "blob_id", "text"),
        UPLOAD("upload_reclaims", "upload_id", "uuid"),
    }

    /** sub: who the grant is for. */
    data class Job(val kind: Kind, val id: String, val sub: String)

    private enum class Outcome { DONE, REFUSED, NO_ANSWER, SKIPPED }

    private val log = LoggerFactory.getLogger(CatchUp::class.java)

    /** Inside the transaction that removes the assets, after removing them: a blob an asset still uses is never queued. */
    fun queueBlobDeletions(blobIds: Collection<String>) {
        if (blobIds.isEmpty()) {
            return
        }
        jdbc.sql(
            """
            insert into blob_deletions (blob_id)
            select ids.id from unnest(cast(:ids as text[])) as ids (id)
             where not exists (select 1 from assets where assets.blob_id = ids.id)
            on conflict (blob_id) do nothing
            """,
        )
            .param("ids", blobIds.toTypedArray())
            .update()
    }

    /** Inside the transaction that cancels or drops these uploads, whose complete was asked for. */
    fun queueUploadReclaims(uploadIds: Collection<UUID>) {
        if (uploadIds.isEmpty()) {
            return
        }
        jdbc.sql("insert into upload_reclaims (upload_id) select unnest(cast(:ids as uuid[])) on conflict (upload_id) do nothing")
            .param("ids", uuidArray(uploadIds))
            .update()
    }

    /**
     * Drops expired pending uploads: uploaderSub's, or (null) anyone's whose
     * complete was asked for. Those whose complete was asked for go to upload_reclaims.
     */
    fun dropExpiredUploads(now: Instant, uploaderSub: String?) {
        jdbc.sql(
            """
            with dropped as (
              delete from uploads
               where status = 'pending' and expires_at <= :now
                 and (uploader_sub = cast(:sub as text) or (cast(:sub as text) is null and complete_requested_at is not null))
              returning id, complete_requested_at
            )
            insert into upload_reclaims (upload_id)
            select id from dropped where complete_requested_at is not null
            on conflict (upload_id) do nothing
            """,
        )
            .param("now", now.forDb())
            .param("sub", uploaderSub)
            .update()
    }

    /**
     * Runs first, then queued jobs (never tried first, then least recently
     * tried), each at most once. One request at a time until the store
     * answers one, then up to CONCURRENCY. Stops when the budget is spent,
     * nothing is queued, or a batch had a request with no answer. Never throws.
     */
    fun run(first: List<Job>, answered: Boolean, budget: Duration = BUDGET) {
        try {
            runQueue(first, answered, budget)
        } catch (error: Exception) {
            log.error("Catching up with the store failed.", error)
        }
    }

    /** A store call's value and whether the store answered. Never throws. */
    fun <T> ask(call: () -> T): StoreAnswer<T> = try {
        StoreAnswer(true, call())
    } catch (error: Exception) {
        StoreAnswer(isStoreRefusal(error), null)
    }

    /** Work the answer doesn't depend on: logged when it fails, never failing the request. */
    fun bestEffort(work: () -> Unit) {
        try {
            work()
        } catch (error: Exception) {
            log.error("Catching up with the store failed.", error)
        }
    }

    private fun runQueue(first: List<Job>, answered: Boolean, budget: Duration) {
        val deadline = System.nanoTime() + budget.toNanos()
        val tried = mutableSetOf<String>()
        val pending = ArrayDeque(first)
        var storeAnswered = answered
        var ranBatch = false
        var droppedExpired = false
        while (true) {
            if (ranBatch && System.nanoTime() >= deadline) {
                return
            }
            if (pending.isEmpty()) {
                if (ranBatch && !storeAnswered) {
                    return
                }
                if (!droppedExpired) {
                    droppedExpired = true
                    dropExpiredUploads(clock.nowMillis(), null)
                }
                pending.addAll(nextJobs(tried, CONCURRENCY))
                if (pending.isEmpty()) {
                    return
                }
            }
            val batch = List(minOf(if (storeAnswered) CONCURRENCY else 1, pending.size)) { pending.removeFirst() }
            tried += batch.map { it.id }
            val outcomes = runAll(batch)
            ranBatch = true
            if (Outcome.NO_ANSWER in outcomes) {
                return
            }
            storeAnswered = storeAnswered || outcomes.any { it != Outcome.SKIPPED }
        }
    }

    private fun runAll(batch: List<Job>): List<Outcome> {
        if (batch.size == 1) {
            return listOf(runJob(batch.single()))
        }
        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            return batch.map { job -> executor.submit<Outcome> { runJob(job) } }.map { it.get() }
        }
    }

    private fun runJob(job: Job): Outcome {
        if (!stillQueued(job)) {
            return Outcome.SKIPPED
        }
        val kind = job.kind
        return try {
            send(job)
            Outcome.DONE
        } catch (error: Exception) {
            val finished = when (kind) {
                Kind.BLOB -> isGone(error)
                Kind.UPLOAD -> nothingFiled(error)
            }
            if (finished) {
                dequeue(job)
                return Outcome.DONE
            }
            jdbc.sql(
                """
                update ${kind.table} set attempts = attempts + 1, last_attempt_at = now(), last_error = :error
                 where ${kind.key} = cast(:id as ${kind.keyType})
                """,
            )
                .param("id", job.id)
                .param("error", describe(error))
                .update()
            if (isStoreRefusal(error)) Outcome.REFUSED else Outcome.NO_ANSWER
        }
    }

    /** Whether the job is still queued. A blob an asset uses again leaves the queue without a request. */
    private fun stillQueued(job: Job): Boolean {
        val kind = job.kind
        if (kind == Kind.UPLOAD) {
            return jdbc.sql("select exists (select 1 from ${kind.table} where ${kind.key} = cast(:id as ${kind.keyType}))")
                .param("id", job.id)
                .query(Boolean::class.java)
                .single()
        }
        val live = jdbc.sql("select exists (select 1 from assets where blob_id = :id) from ${kind.table} where ${kind.key} = :id")
            .param("id", job.id)
            .query(Boolean::class.java)
            .optional()
            .orElse(null)
        if (live == true) {
            dequeue(job)
        }
        return live == false
    }

    private fun send(job: Job) {
        if (job.kind == Kind.BLOB) {
            val grant = grants.issue(GrantRequest.Delete(job.sub, job.id))
            store.deleteBlob(job.id, grant.token, STORE_TIMEOUT)
            dequeue(job)
            return
        }
        val uploadId = UUID.fromString(job.id)
        val grant = grants.issue(GrantRequest.Complete(job.sub, uploadId))
        val info = store.completeUpload(job.id, grant.token, STORE_TIMEOUT)
        transactions.inTransaction {
            queueBlobDeletions(listOf(info.blobId))
            dequeue(job)
        }
    }

    private fun dequeue(job: Job) {
        val kind = job.kind
        jdbc.sql("delete from ${kind.table} where ${kind.key} = cast(:id as ${kind.keyType})").param("id", job.id).update()
    }

    /** Queued jobs not tried in this catch-up: never tried first, then least recently tried. */
    private fun nextJobs(tried: Set<String>, limit: Int): List<Job> =
        jdbc.sql(
            """
            select kind, id from (
              select 'blob' as kind, blob_id as id, last_attempt_at, requested_at from blob_deletions
              union all
              select 'upload', cast(upload_id as text), last_attempt_at, requested_at from upload_reclaims
            ) queued
            where not (id = any(cast(:tried as text[])))
            order by last_attempt_at nulls first, requested_at, id
            limit :limit
            """,
        )
            .param("tried", tried.toTypedArray())
            .param("limit", limit)
            .query { rs, _ ->
                Job(if (rs.getString("kind") == "blob") Kind.BLOB else Kind.UPLOAD, rs.getString("id"), Folders.SYSTEM_SUB)
            }
            .list()

    private fun describe(error: Exception): String {
        val text = if (error is StoreRequestException && error.status != null) {
            "${error.status} ${error.code?.wire ?: "no code"}: ${error.message}"
        } else {
            error.message ?: error.javaClass.simpleName
        }
        return text.take(MAX_ERROR_LENGTH)
    }

    companion object {
        /** How long one catch-up keeps starting requests to the store. Its first batch always goes. */
        val BUDGET: Duration = Duration.ofSeconds(2)

        /** Requests in flight at once, after the store has answered one. */
        const val CONCURRENCY = 4

        val STORE_TIMEOUT: Duration = Duration.ofSeconds(3)

        private const val MAX_ERROR_LENGTH = 500

        /** Refusals of complete that mean the store filed no blob for the upload, and won't without another complete. */
        private val NOTHING_FILED = setOf(
            ErrorCode.NOT_FOUND,
            ErrorCode.CONFLICT,
            ErrorCode.UNSUPPORTED_TYPE,
            ErrorCode.PAYLOAD_TOO_LARGE,
            ErrorCode.QUOTA_EXCEEDED,
        )

        /** The store's own refusal (an ApiError body). A tunnel or proxy answering for a PC that is off has none. */
        fun isStoreRefusal(error: Throwable): Boolean =
            error is StoreRequestException && error.status != null && error.code != null

        /** A delete is done on 204, and on the store's 404 not_found for that blob (a proxy's 404, or no_route, isn't). */
        private fun isGone(error: Throwable): Boolean =
            isStoreRefusal(error) && (error as StoreRequestException).status == 404 && error.code == ErrorCode.NOT_FOUND

        private fun nothingFiled(error: Throwable): Boolean =
            isStoreRefusal(error) && (error as StoreRequestException).code in NOTHING_FILED
    }
}
