package archive.api.status

import archive.api.contract.StatusResponse
import archive.grant.GrantFixtures
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.test.assertTrue
import kotlin.test.fail

val START: Instant = GrantFixtures.NOW

/** Timers that fire only when the test says so, all those of one length at once. */
class ManualTimer : StatusTimer {
    private val pending = mutableListOf<Pair<Duration, () -> Unit>>()
    private val asked = mutableListOf<Duration>()

    @Synchronized
    override fun after(delay: Duration, action: () -> Unit) {
        pending += delay to action
        asked += delay
    }

    /** Every delay asked for so far, in order. */
    @Synchronized
    fun asked(): List<Duration> = asked.toList()

    fun fire(delay: Duration = StatusMonitor.CHECK_TIMEOUT) {
        val due = synchronized(this) {
            val (now, later) = pending.partition { it.first == delay }
            pending.clear()
            pending += later
            now
        }
        due.forEach { it.second() }
    }

    @Synchronized
    fun clear() {
        pending.clear()
        asked.clear()
    }
}

/** on: answers. off: fails at once. hang: answers only to the interrupt. deaf: ignores the interrupt until released. */
enum class StoreMode { ON, OFF, HANG, DEAF }

/** A stand-in for the store's /health that counts the calls. */
class FakeHealth(@Volatile var mode: StoreMode) {
    val calls = AtomicInteger()
    val timeouts = CopyOnWriteArrayList<Duration>()
    val interrupted = CountDownLatch(1)
    private val entered = Semaphore(0)
    private val released = CountDownLatch(1)

    fun check(timeout: Duration) {
        calls.incrementAndGet()
        timeouts += timeout
        entered.release()
        when (mode) {
            StoreMode.ON -> Unit
            StoreMode.OFF -> throw IOException("Connection refused by 127.0.0.1:4302")
            StoreMode.HANG -> try {
                CountDownLatch(1).await()
            } catch (error: InterruptedException) {
                interrupted.countDown()
                throw error
            }
            StoreMode.DEAF -> while (true) {
                try {
                    released.await()
                    return
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
            }
        }
    }

    /** Waits until a call has started. */
    fun awaitCall() {
        assertTrue(entered.tryAcquire(5, TimeUnit.SECONDS), "the store was never asked")
    }

    fun release() = released.countDown()
}

private val callers = Executors.newVirtualThreadPerTaskExecutor()

/** monitor.current() on its own thread. */
fun startCaller(monitor: StatusMonitor): CompletableFuture<StatusResponse> =
    CompletableFuture.supplyAsync({ monitor.current() }, callers)

fun <T> CompletableFuture<T>.result(): T = get(5, TimeUnit.SECONDS)

/** The exception a caller failed with. */
fun CompletableFuture<*>.failure(): Throwable {
    val error = runCatching { get(5, TimeUnit.SECONDS) }.exceptionOrNull() ?: fail("the caller did not fail")
    return error.cause ?: error
}

/** Waits for a condition other threads make true; the bound is only a backstop. */
fun eventually(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (!condition()) {
        if (System.nanoTime() > deadline) {
            fail("never happened: $what")
        }
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
    }
}
