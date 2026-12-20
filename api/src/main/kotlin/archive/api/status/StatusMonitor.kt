package archive.api.status

import archive.api.contract.StatusResponse
import archive.api.contract.StatusState
import archive.api.storeclient.StoreRequestException
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Runs an action once a delay has passed. Tests fire theirs by hand. */
fun interface StatusTimer {
    fun after(delay: Duration, action: () -> Unit)
}

object SystemStatusTimer : StatusTimer {
    override fun after(delay: Duration, action: () -> Unit) {
        CompletableFuture.delayedExecutor(delay.toNanos(), TimeUnit.NANOSECONDS).execute(action)
    }
}

/** The cache failed or took too long, so this request has no answer. The message is for the log only. */
class StatusUnavailable(override val message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Answers from the cache while the entry is fresh. Otherwise one caller
 * checks the store (callers in this process wait for that check), and a store
 * that fails or misses the timeout is off. A cache read gets the same timeout
 * and a whole check twice that (the claim's TTL), so a hung cache fails
 * requests instead of holding them. Work past its time is interrupted. A
 * failed check is logged with a fixed sentence only, never the store's address.
 */
class StatusMonitor(
    private val cache: StatusCache,
    /** The store's /health: returns when it answered well, throws otherwise. */
    private val checkHealth: (timeout: Duration) -> Unit,
    private val clock: Clock,
    private val timeout: Duration = CHECK_TIMEOUT,
    private val timer: StatusTimer = SystemStatusTimer,
) {
    init {
        require(timeout > Duration.ZERO && timeout < MAX_AGE.dividedBy(2)) {
            "The status check timeout must be over 0 and under ${MAX_AGE.dividedBy(2).toMillis()} ms."
        }
    }

    /** Under the max age, so the instance that checked can claim the next check. */
    private val claimTtl: Duration = timeout.multipliedBy(2)
    private val lock = Any()
    private var inFlight: CompletableFuture<StatusEntry?>? = null
    private val waiting = AtomicInteger()

    fun current(): StatusResponse {
        val cached = within(timeout, "Reading the status cache") { cache.read() }.await()
        if (cached != null && isFresh(cached.checkedAt, clock.instant())) {
            return response(cached)
        }
        val check = synchronized(lock) {
            inFlight ?: within(claimTtl, "Refreshing the status", ::refresh).also { started ->
                inFlight = started
                started.whenComplete { _, _ -> synchronized(lock) { inFlight = null } }
            }
        }
        waiting.incrementAndGet()
        try {
            return response(check.await())
        } finally {
            waiting.decrementAndGet()
        }
    }

    /** How many callers wait on a check now. */
    internal fun callersWaiting(): Int = waiting.get()

    private fun refresh(): StatusEntry? {
        val claimed = cache.claimCheck(claimTtl)
        val latest = cache.read()
        if (!claimed || (latest != null && isFresh(latest.checkedAt, clock.instant()))) {
            return latest
        }
        val entry = StatusEntry(checkStore(), clock.instant().truncatedTo(ChronoUnit.MILLIS))
        cache.write(entry)
        return entry
    }

    private fun checkStore(): StatusState {
        val check = within(timeout, "The status check") { checkHealth(timeout) }
        return try {
            check.get()
            StatusState.ON
        } catch (error: ExecutionException) {
            log.warn("The store's health check failed, so the status is off. {}", reason(error.cause))
            StatusState.OFF
        }
    }

    /** The store client's and the timer's sentences are fixed; any other error's text may name the store's address. */
    private fun reason(error: Throwable?): String = when (error) {
        is StoreRequestException -> "reason=\"${error.message}\" httpStatus=${error.status ?: "none"}"
        is StatusUnavailable -> "reason=\"${error.message}\""
        else -> "reason=${error?.javaClass?.name}"
    }

    /**
     * Runs work on its own virtual thread. Past the limit the answer is a
     * failure and the thread is interrupted. The limit starts before the work
     * does, so work that has started always has its limit running.
     */
    private fun <T> within(limit: Duration, what: String, work: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        val worker = Thread.ofVirtual().name("archive-status").unstarted {
            try {
                result.complete(work())
            } catch (error: Throwable) {
                result.completeExceptionally(error)
            }
        }
        timer.after(limit) {
            if (result.completeExceptionally(StatusUnavailable("$what took longer than ${limit.toMillis()} ms."))) {
                worker.interrupt()
            }
        }
        worker.start()
        return result
    }

    private fun <T> CompletableFuture<T>.await(): T = try {
        get()
    } catch (error: ExecutionException) {
        val cause = error.cause
        throw if (cause is StatusUnavailable) StatusUnavailable(cause.message) else StatusUnavailable("The status cache failed.", cause)
    }

    private fun response(entry: StatusEntry?): StatusResponse =
        if (entry == null) StatusResponse(StatusState.UNKNOWN, null) else StatusResponse(entry.state, entry.checkedAt)

    companion object {
        private val log = LoggerFactory.getLogger(StatusMonitor::class.java)
        val CHECK_TIMEOUT: Duration = Duration.ofSeconds(3)
        val MAX_AGE: Duration = Duration.ofSeconds(StatusResponse.MAX_AGE_SECONDS.toLong())

        /** Under a minute old. An entry a minute or more ahead of the clock (the clock moved back) is stale too. */
        fun isFresh(checkedAt: Instant, now: Instant): Boolean = Duration.between(checkedAt, now).abs() < MAX_AGE
    }
}
