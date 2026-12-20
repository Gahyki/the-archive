package archive.store.derivatives

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs one job at a time, in order, on its own thread from start() on. A key
 * is queued at most once; cancel drops it or stops it. A key that is running
 * is left alone unless again asks for one more run after it.
 */
class JobQueue(private val onError: (String, Throwable) -> Unit) {
    private class Running(val key: String, val cancel: CancelToken)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val waiting = LinkedHashMap<String, (CancelToken) -> Unit>()
    private var running: Running? = null
    private var stopped = false
    private var worker: Thread? = null

    /** Jobs queued before this wait for it. */
    fun start() = lock.withLock {
        if (worker == null && !stopped) {
            worker = Thread.ofPlatform().name("archive-store-copies").daemon().start(::work)
        }
    }

    fun enqueue(key: String, again: Boolean = false, job: (CancelToken) -> Unit) {
        lock.withLock {
            if (stopped || key in waiting || (running?.key == key && !again)) {
                return
            }
            waiting[key] = job
            changed.signalAll()
        }
    }

    fun cancel(key: String) {
        val stopping = lock.withLock {
            waiting.remove(key)
            running?.takeIf { it.key == key }
        }
        stopping?.cancel?.cancel()
    }

    /** Jobs queued or running. */
    val pending: Int get() = lock.withLock { waiting.size + (if (running != null) 1 else 0) }

    /** Waits until nothing is queued or running. */
    fun idle(timeoutMillis: Long = 60_000): Unit = lock.withLock {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (running != null || waiting.isNotEmpty()) {
            val left = deadline - System.nanoTime()
            check(left > 0) { "jobs still running" }
            changed.awaitNanos(left)
        }
    }

    /** Drops what's queued, stops what's running, and waits for the worker to end. */
    fun stop() {
        val (stopping, thread) = lock.withLock {
            stopped = true
            waiting.clear()
            changed.signalAll()
            running to worker
        }
        stopping?.cancel?.cancel()
        thread?.join(TimeUnit.SECONDS.toMillis(30))
    }

    private fun work() {
        while (true) {
            val (current, job) = lock.withLock {
                while (!stopped && waiting.isEmpty()) {
                    changed.await()
                }
                if (stopped) {
                    return
                }
                val key = waiting.keys.first()
                val job = waiting.remove(key)!!
                Running(key, CancelToken()).also { running = it } to job
            }
            try {
                job(current.cancel)
            } catch (error: Throwable) {
                if (error !is CancelledException) {
                    onError(current.key, error)
                }
            } finally {
                lock.withLock {
                    running = null
                    changed.signalAll()
                }
            }
        }
    }
}
