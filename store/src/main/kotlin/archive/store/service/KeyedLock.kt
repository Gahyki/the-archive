package archive.store.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Runs work one at a time per key. */
class KeyedLock {
    private class Entry {
        val lock = ReentrantLock()
        var users = 0
    }

    private val entries = ConcurrentHashMap<String, Entry>()

    fun <T> run(key: String, work: () -> T): T {
        val entry = entries.compute(key) { _, found -> (found ?: Entry()).also { it.users += 1 } }!!
        try {
            return entry.lock.withLock(work)
        } finally {
            entries.compute(key) { _, found -> found?.takeIf { (--it.users) > 0 } }
        }
    }
}
