package archive.api.status

import archive.api.contract.StatusResponse
import archive.api.contract.StatusState
import archive.api.testing.TestJson
import archive.grant.TestClock
import archive.openapi.OpenApiSpec
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val TIMEOUT: Duration = StatusMonitor.CHECK_TIMEOUT
private val CLAIM_TTL: Duration = TIMEOUT.multipliedBy(2)

private fun at(millis: Long): Instant = START.plusMillis(millis)

private fun answer(state: StatusState, checkedAt: Instant) = StatusResponse(state, checkedAt, 60)

const val FAILED_CHECK = "The store's health check failed, so the status is off."

/** The failed-check log lines in what a test printed, from the message on. */
fun failedCheckLines(output: CapturedOutput): List<String> =
    output.all.lines().filter { FAILED_CHECK in it }.map { FAILED_CHECK + it.substringAfter(FAILED_CHECK) }

class MonitorSetup(mode: StoreMode, val clock: TestClock = TestClock(), cache: StatusCache? = null) {
    val store = FakeHealth(mode)
    val timer = ManualTimer()
    val monitor = StatusMonitor(cache ?: MemoryStatusCache(clock), store::check, clock, timer = timer)
}

enum class HungCall { FIRST_READ, CLAIM_CHECK, READ, WRITE }

/** The memory cache, but one call blocks until interrupted: the first read, the claim, the read after the claim, or the write. */
class CacheWithOneHungCall(clock: TestClock, private val hung: HungCall) : StatusCache {
    private val memory = MemoryStatusCache(clock)
    private val hungCall = CountDownLatch(1)

    @Volatile
    private var armed = true

    @Volatile
    private var claimed = false

    private fun <T> once(hangs: Boolean, call: () -> T): T {
        if (armed && hangs) {
            armed = false
            hungCall.countDown()
            CountDownLatch(1).await()
        }
        return call()
    }

    fun awaitHung() = assertTrue(hungCall.await(5, TimeUnit.SECONDS), "the cache call never started")

    override fun read() = once(hung == HungCall.FIRST_READ || (hung == HungCall.READ && claimed)) { memory.read() }

    override fun claimCheck(ttl: Duration): Boolean {
        claimed = true
        return once(hung == HungCall.CLAIM_CHECK) { memory.claimCheck(ttl) }
    }

    override fun write(entry: StatusEntry) = once(hung == HungCall.WRITE) { memory.write(entry) }
}

class StatusMonitorTest {
    private val releases = mutableListOf<FakeHealth>()

    @AfterTest
    fun releaseDeafStores() = releases.forEach { it.release() }

    @Test
    fun `the first caller checks the store once and gets the shared shape`() {
        val setup = MonitorSetup(StoreMode.ON)
        val response = setup.monitor.current()
        assertEquals(answer(StatusState.ON, START), response)
        assertEquals(emptyList(), OpenApiSpec.api.checkSchema("StatusResponse", TestJson.mapper.writeValueAsString(response)))
        assertEquals(1, setup.store.calls.get())
    }

    @Test
    fun `100 concurrent callers, then 100 more over the minute, cause one health request`() {
        val setup = MonitorSetup(StoreMode.ON)
        val first = List(100) { startCaller(setup.monitor) }.map { it.result() }
        assertTrue(first.all { it == answer(StatusState.ON, START) })
        assertEquals(1, setup.store.calls.get())

        repeat(100) {
            setup.clock.advance(590)
            assertEquals(START, setup.monitor.current().checkedAt)
        }
        assertEquals(1, setup.store.calls.get())

        setup.clock.advance(1_000)
        val next = List(100) { startCaller(setup.monitor) }.map { it.result() }
        assertEquals(2, setup.store.calls.get())
        assertTrue(next.all { it.checkedAt == at(60_000) })
    }

    @Test
    fun `a store that refuses is off, and the answer carries no error detail`() {
        val setup = MonitorSetup(StoreMode.OFF)
        val response = setup.monitor.current()
        assertEquals(answer(StatusState.OFF, START), response)
        assertEquals(1, setup.store.calls.get())
        val json = TestJson.mapper.writeValueAsString(response)
        assertEquals(setOf("state", "checkedAt", "maxAgeSeconds"), TestJson.mapper.readTree(json).propertyNames().toSet())
        assertFalse("refused" in json || "4302" in json, json)
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a failed check is logged by the error's type, not its text, and a good check is not logged`(output: CapturedOutput) {
        assertEquals(StatusState.ON, MonitorSetup(StoreMode.ON).monitor.current().state)
        assertEquals(emptyList(), failedCheckLines(output))

        assertEquals(StatusState.OFF, MonitorSetup(StoreMode.OFF).monitor.current().state)
        assertEquals(listOf("$FAILED_CHECK reason=java.io.IOException"), failedCheckLines(output))
        assertFalse("4302" in output.all || "refused" in output.all, output.all)
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a check that misses the timeout is logged with the timer's sentence`(output: CapturedOutput) {
        val setup = MonitorSetup(StoreMode.HANG)
        val caller = startCaller(setup.monitor)
        setup.store.awaitCall()
        setup.timer.fire()
        assertEquals(StatusState.OFF, caller.result().state)
        assertEquals(listOf("$FAILED_CHECK reason=\"The status check took longer than 3000 ms.\""), failedCheckLines(output))
    }

    @Test
    fun `a store that never answers is off when the timeout fires, and callers wait for that one check`() {
        val setup = MonitorSetup(StoreMode.HANG)
        val callers = List(100) { startCaller(setup.monitor) }
        setup.store.awaitCall()
        eventually("100 callers wait on the check") { setup.monitor.callersWaiting() == 100 }
        assertEquals(1, setup.store.calls.get())
        assertEquals(listOf(TIMEOUT), setup.store.timeouts)
        assertEquals(1L, setup.store.interrupted.count)
        assertTrue(callers.none { it.isDone })

        setup.clock.advance(TIMEOUT.toMillis())
        setup.timer.fire()
        assertTrue(setup.store.interrupted.await(5, TimeUnit.SECONDS), "the health call was not interrupted")
        val answers = callers.map { it.result() }
        assertTrue(answers.all { it == answer(StatusState.OFF, at(TIMEOUT.toMillis())) })
        assertEquals(1, setup.store.calls.get())
    }

    @Test
    fun `the timeout holds even when the health call ignores it`() {
        val setup = MonitorSetup(StoreMode.DEAF)
        releases += setup.store
        val caller = startCaller(setup.monitor)
        setup.store.awaitCall()
        eventually("the caller waits on the check") { setup.monitor.callersWaiting() == 1 }
        assertFalse(caller.isDone)
        setup.timer.fire()
        assertEquals(StatusState.OFF, caller.result().state)
        assertEquals(1, setup.store.calls.get())
    }

    @Test
    fun `recovery - off stays off for a minute, then the next check finds it on, and back`() {
        val setup = MonitorSetup(StoreMode.OFF)
        assertEquals(StatusState.OFF, setup.monitor.current().state)

        setup.store.mode = StoreMode.ON
        setup.clock.advance(59_999)
        assertEquals(StatusState.OFF, setup.monitor.current().state)
        assertEquals(1, setup.store.calls.get())

        setup.clock.advance(1)
        assertEquals(answer(StatusState.ON, at(60_000)), setup.monitor.current())
        assertEquals(2, setup.store.calls.get())

        setup.store.mode = StoreMode.OFF
        setup.clock.advance(60_000)
        assertEquals(StatusState.OFF, setup.monitor.current().state)
        assertEquals(3, setup.store.calls.get())
    }

    @Test
    fun `an entry a minute or more ahead of the clock (the clock moved back) is checked again`() {
        for (ahead in listOf(60_000L, 10 * 60_000L)) {
            val clock = TestClock()
            val cache = MemoryStatusCache(clock)
            cache.write(StatusEntry(StatusState.OFF, at(ahead)))
            val setup = MonitorSetup(StoreMode.ON, clock, cache)
            assertEquals(answer(StatusState.ON, START), setup.monitor.current(), "$ahead ms ahead")
            assertEquals(1, setup.store.calls.get())
        }
    }

    @Test
    fun `an entry less than a minute ahead of the clock is still fresh`() {
        val clock = TestClock()
        val cache = MemoryStatusCache(clock)
        cache.write(StatusEntry(StatusState.OFF, at(59_999)))
        val setup = MonitorSetup(StoreMode.ON, clock, cache)
        assertEquals(StatusState.OFF, setup.monitor.current().state)
        assertEquals(0, setup.store.calls.get())
    }

    @Test
    fun `a failed cache write fails those callers, and the next caller checks again`() {
        val clock = TestClock()
        val memory = MemoryStatusCache(clock)
        var failWrites = 1
        val cache = object : StatusCache by memory {
            override fun write(entry: StatusEntry) {
                if (failWrites > 0) {
                    failWrites -= 1
                    throw IllegalStateException("KV unavailable")
                }
                memory.write(entry)
            }
        }
        val setup = MonitorSetup(StoreMode.ON, clock, cache)
        val error = assertFailsWith<StatusUnavailable> { setup.monitor.current() }
        assertEquals("The status cache failed.", error.message)
        assertEquals("KV unavailable", error.cause?.message)
        clock.advance(CLAIM_TTL.toMillis())
        assertEquals(StatusState.ON, setup.monitor.current().state)
        assertEquals(2, setup.store.calls.get())
    }

    @ParameterizedTest
    @EnumSource(HungCall::class, names = ["CLAIM_CHECK", "READ", "WRITE"])
    fun `a cache call inside a check that never returns fails its callers when the claim ends`(hung: HungCall) {
        val clock = TestClock()
        val cache = CacheWithOneHungCall(clock, hung)
        val setup = MonitorSetup(StoreMode.ON, clock, cache)
        val first = startCaller(setup.monitor)
        cache.awaitHung()
        val second = startCaller(setup.monitor)
        eventually("both callers wait on the check") { setup.monitor.callersWaiting() == 2 }
        assertFalse(first.isDone)
        assertFalse(second.isDone)

        clock.advance(CLAIM_TTL.toMillis())
        setup.timer.fire(CLAIM_TTL)
        for (caller in listOf(first, second)) {
            val error = caller.failure()
            assertTrue(error is StatusUnavailable, error.toString())
            assertEquals("Refreshing the status took longer than 6000 ms.", error.message)
            assertNull(error.cause, "the timer's own error, repeated")
        }

        assertEquals(answer(StatusState.ON, at(CLAIM_TTL.toMillis())), setup.monitor.current())
        assertEquals(if (hung == HungCall.WRITE) 2 else 1, setup.store.calls.get())
    }

    @Test
    fun `a first cache read that never returns fails only that caller, at the check timeout`() {
        val clock = TestClock()
        val cache = CacheWithOneHungCall(clock, HungCall.FIRST_READ)
        val setup = MonitorSetup(StoreMode.ON, clock, cache)
        val caller = startCaller(setup.monitor)
        cache.awaitHung()
        assertFalse(caller.isDone)
        setup.timer.fire(TIMEOUT)
        val error = caller.failure()
        assertEquals("Reading the status cache took longer than 3000 ms.", error.message)
        assertNull(error.cause, "the timer's own error, repeated")
        assertEquals(0, setup.store.calls.get())
        assertEquals(StatusState.ON, setup.monitor.current().state)
    }

    @Test
    fun `a timeout of half a minute or more is refused, so a claim always ends before the entry is stale`() {
        val clock = TestClock()
        for (timeout in listOf(Duration.ZERO, Duration.ofMillis(-1), Duration.ofSeconds(30), Duration.ofSeconds(60))) {
            assertFailsWith<IllegalArgumentException>(timeout.toString()) {
                StatusMonitor(MemoryStatusCache(clock), {}, clock, timeout)
            }
        }
        StatusMonitor(MemoryStatusCache(clock), {}, clock, Duration.ofMillis(29_999))
    }
}

/** The monitor on the real timer, which alone ends a cache call that hangs or a health call that ignores its interrupt. */
class SystemStatusTimerTest {
    private val limit = Duration.ofMillis(100)

    /** What block returned and how many ms it took. */
    private fun <T> timed(block: () -> T): Pair<T, Long> {
        val started = System.nanoTime()
        val value = block()
        return value to (System.nanoTime() - started) / 1_000_000
    }

    @Test
    @ExtendWith(OutputCaptureExtension::class)
    fun `a health call that ignores its interrupt is off at the timeout`(output: CapturedOutput) {
        val store = FakeHealth(StoreMode.DEAF)
        try {
            val clock = TestClock()
            val monitor = StatusMonitor(MemoryStatusCache(clock), store::check, clock, limit)
            val (answer, took) = timed { startCaller(monitor).result() }
            assertEquals(StatusState.OFF, answer.state)
            assertTrue(took in 90..<2_000, "answered after $took ms")
            assertTrue(store.interrupted.await(5, TimeUnit.SECONDS), "the health call was not interrupted")
            assertEquals(listOf("$FAILED_CHECK reason=\"The status check took longer than 100 ms.\""), failedCheckLines(output))
        } finally {
            store.release()
        }
    }

    @Test
    fun `a first cache read that never returns fails at the timeout`() {
        val clock = TestClock()
        val monitor = StatusMonitor(CacheWithOneHungCall(clock, HungCall.FIRST_READ), {}, clock, limit)
        val (error, took) = timed { startCaller(monitor).failure() }
        assertEquals("Reading the status cache took longer than 100 ms.", error.message)
        assertTrue(took in 90..<2_000, "failed after $took ms")
    }

    @Test
    fun `a claim that never returns fails at twice the timeout`() {
        val clock = TestClock()
        val monitor = StatusMonitor(CacheWithOneHungCall(clock, HungCall.CLAIM_CHECK), {}, clock, limit)
        val (error, took) = timed { startCaller(monitor).failure() }
        assertEquals("Refreshing the status took longer than 200 ms.", error.message)
        assertTrue(took in 190..<2_000, "failed after $took ms")
    }
}

class SharedStatusCacheTest {
    @Test
    fun `while one instance checks, the other answers the cached entry without checking`() {
        val clock = TestClock()
        val cache = MemoryStatusCache(clock)
        cache.write(StatusEntry(StatusState.OFF, at(-61_000)))
        val a = MonitorSetup(StoreMode.HANG, clock, cache)
        val b = MonitorSetup(StoreMode.ON, clock, cache)

        val checking = startCaller(a.monitor)
        a.store.awaitCall()
        assertEquals(answer(StatusState.OFF, at(-61_000)), b.monitor.current())
        assertEquals(0, b.store.calls.get())

        a.timer.fire()
        assertEquals(StatusState.OFF, checking.result().state)
        assertEquals(START, b.monitor.current().checkedAt)
        assertEquals(0, b.store.calls.get())
    }

    @Test
    fun `with no entry yet, the other instance answers unknown`() {
        val clock = TestClock()
        val cache = MemoryStatusCache(clock)
        val a = MonitorSetup(StoreMode.HANG, clock, cache)
        val b = MonitorSetup(StoreMode.ON, clock, cache)
        val checking = startCaller(a.monitor)
        a.store.awaitCall()
        assertEquals(StatusResponse(StatusState.UNKNOWN, null, 60), b.monitor.current())
        assertEquals(0, b.store.calls.get())
        a.timer.fire()
        checking.result()
    }

    @Test
    fun `an entry written just before this instance's claim is used, not checked again`() {
        val clock = TestClock()
        val memory = MemoryStatusCache(clock)
        val cache = object : StatusCache by memory {
            override fun claimCheck(ttl: Duration): Boolean {
                memory.write(StatusEntry(StatusState.ON, START))
                return memory.claimCheck(ttl)
            }
        }
        val setup = MonitorSetup(StoreMode.OFF, clock, cache)
        assertEquals(StatusState.ON, setup.monitor.current().state)
        assertEquals(0, setup.store.calls.get())
    }
}

class MemoryStatusCacheTest {
    @Test
    fun `one claim at a time for the TTL it was taken with, and a clock moved back frees it`() {
        val clock = TestClock()
        val cache = MemoryStatusCache(clock)
        assertTrue(cache.claimCheck(Duration.ofMillis(2_500)))
        assertFalse(cache.claimCheck(Duration.ofMillis(10_000)))
        clock.advance(2_499)
        assertFalse(cache.claimCheck(Duration.ofMillis(10_000)))
        clock.advance(1)
        assertTrue(cache.claimCheck(Duration.ofMillis(10_000)))
        clock.advance(9_999)
        assertFalse(cache.claimCheck(Duration.ofMillis(2_500)))
        clock.advance(1)
        assertTrue(cache.claimCheck(Duration.ofMillis(2_500)))
        clock.advance(-60_000)
        assertTrue(cache.claimCheck(Duration.ofMillis(2_500)))
    }

    @Test
    fun `the monitor claims for twice the timeout`() {
        val clock = TestClock()
        val memory = MemoryStatusCache(clock)
        val claims = mutableListOf<Duration>()
        val cache = object : StatusCache by memory {
            override fun claimCheck(ttl: Duration): Boolean {
                claims += ttl
                return memory.claimCheck(ttl)
            }
        }
        MonitorSetup(StoreMode.ON, clock, cache).monitor.current()
        assertEquals(listOf(CLAIM_TTL), claims)
    }

    @Test
    fun `unknown is never stored`() {
        assertFailsWith<IllegalArgumentException> { StatusEntry(StatusState.UNKNOWN, START) }
    }
}
