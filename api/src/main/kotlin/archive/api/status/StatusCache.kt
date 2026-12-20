package archive.api.status

import archive.api.contract.StatusState
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** The last check of the store's /health. Unknown is never stored. */
data class StatusEntry(val state: StatusState, val checkedAt: Instant) {
    init {
        require(state != StatusState.UNKNOWN) { "Only on and off are stored." }
    }
}

/**
 * Where the one status entry lives, shared by every caller of this api.
 * In-process now. On Vercel a shared KV keeps the same three calls so all
 * instances share one entry; it plugs in at StatusConfig.statusCache and must
 * check what it reads (StatusEntry refuses unknown). The monitor stops
 * waiting on a call that takes too long and interrupts it, but a KV client
 * may not stop on an interrupt, so give it its own request timeout too.
 */
interface StatusCache {
    fun read(): StatusEntry?

    fun write(entry: StatusEntry)

    /**
     * Takes the right to run the next check for ttl; false while someone else
     * holds it. A KV does this with one atomic set-if-absent with expiry
     * (Redis SET NX PX); without one, more than one instance may check at once.
     */
    fun claimCheck(ttl: Duration): Boolean
}

/** One process's cache. Two monitors sharing it behave like two instances sharing a KV. */
class MemoryStatusCache(private val clock: Clock) : StatusCache {
    private var entry: StatusEntry? = null
    private var claimedAt: Instant? = null
    private var claimTtl: Duration = Duration.ZERO

    @Synchronized
    override fun read(): StatusEntry? = entry

    @Synchronized
    override fun write(entry: StatusEntry) {
        this.entry = entry
    }

    /** A claim taken later than now (the clock moved back) no longer holds. */
    @Synchronized
    override fun claimCheck(ttl: Duration): Boolean {
        val now = clock.instant()
        val held = claimedAt
        if (held != null && !now.isBefore(held) && Duration.between(held, now) < claimTtl) {
            return false
        }
        claimedAt = now
        claimTtl = ttl
        return true
    }
}
