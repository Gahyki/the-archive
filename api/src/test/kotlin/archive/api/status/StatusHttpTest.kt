package archive.api.status

import archive.api.config.ApiConfig
import archive.api.storeclient.HttpStoreClient
import archive.api.storeclient.StoreClient
import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.grant.TestClock
import archive.openapi.SpecResponse
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The memory cache, replaced fresh for each test, with hooks that make a call fail or hang. */
class TestStatusCache(private val clock: Clock) : StatusCache {
    @Volatile
    private var memory = MemoryStatusCache(clock)

    @Volatile
    var beforeRead: () -> Unit = {}

    @Volatile
    var beforeClaim: () -> Unit = {}

    fun reset() {
        memory = MemoryStatusCache(clock)
        beforeRead = {}
        beforeClaim = {}
    }

    override fun read(): StatusEntry? {
        beforeRead()
        return memory.read()
    }

    override fun write(entry: StatusEntry) = memory.write(entry)

    override fun claimCheck(ttl: Duration): Boolean {
        beforeClaim()
        return memory.claimCheck(ttl)
    }
}

/** The real store client, noting the timeout of each health call. */
class RecordingStoreClient(private val real: StoreClient) : StoreClient by real {
    val healthTimeouts = CopyOnWriteArrayList<Duration>()

    override fun health(timeout: Duration) {
        healthTimeouts += timeout
        real.health(timeout)
    }
}

/** GET /api/status through the real app, with the real store client against a store on loopback. */
@Import(StatusHttpTest.Setup::class)
@ExtendWith(OutputCaptureExtension::class)
class StatusHttpTest : ApiHttpTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Setup {
        @Bean
        @Primary
        fun testClock() = TestClock()

        @Bean
        @Primary
        fun manualStatusTimer() = ManualTimer()

        @Bean
        @Primary
        fun testStatusCache(clock: TestClock) = TestStatusCache(clock)

        @Bean
        @Primary
        fun recordingStoreClient(config: ApiConfig, json: JsonMapper) =
            RecordingStoreClient(HttpStoreClient(config.storeUrl, config.storeInternalUrl, json))
    }

    companion object {
        private val store = FakeStoreServer()
        private val callers = Executors.newVirtualThreadPerTaskExecutor()

        @JvmStatic
        @DynamicPropertySource
        fun storeAddress(registry: DynamicPropertyRegistry) {
            registry.add("ARCHIVE_STORE_URL") { store.url }
            registry.add("ARCHIVE_STORE_INTERNAL_URL") { store.url }
        }

        @JvmStatic
        @AfterAll
        fun stopStore() = store.close()
    }

    @Autowired
    lateinit var clock: TestClock

    @Autowired
    lateinit var timer: ManualTimer

    @Autowired
    lateinit var cache: TestStatusCache

    @Autowired
    lateinit var storeClient: RecordingStoreClient

    @Autowired
    lateinit var monitor: StatusMonitor

    private val owner = TestAccounts.headers(TestAccounts.OWNER)

    @BeforeEach
    fun fresh() {
        store.reset()
        clock.now = START
        cache.reset()
        timer.clear()
        storeClient.healthTimeouts.clear()
    }

    private fun getStatus(headers: Map<String, String> = owner) = http.get("/api/status", headers)

    private fun getStatusLater(): CompletableFuture<SpecResponse> = CompletableFuture.supplyAsync({ getStatus() }, callers)

    private fun SpecResponse.state() = json().path("state").asString()

    private fun SpecResponse.checkedAt(): Instant = Instant.parse(json().path("checkedAt").asString())

    @Test
    fun `needs an admitted account, and a refused caller never reaches the store`() {
        val anonymous = http.get("/api/status")
        assertEquals(401, anonymous.status)
        assertEquals("unauthenticated", anonymous.errorCode())
        assertEquals("no-store", anonymous.header("Cache-Control"))

        val member = getStatus(TestAccounts.headers(TestAccounts.MEMBER))
        assertEquals(403, member.status)
        assertEquals("forbidden", member.errorCode())
        assertEquals("no-store", member.header("Cache-Control"))

        assertEquals(0, store.hits.get())
    }

    @Test
    fun `answers the shared shape with private caching for the seconds left, never a CDN copy`() {
        val first = getStatus(TestAccounts.headers(TestAccounts.PREMIUM))
        assertEquals(200, first.status)
        val body = first.json()
        assertEquals(setOf("state", "checkedAt", "maxAgeSeconds"), body.propertyNames().toSet())
        assertEquals("on", body.path("state").asString())
        assertEquals(START, Instant.parse(body.path("checkedAt").asString()))
        assertEquals(60, body.path("maxAgeSeconds").asInt())
        assertEquals("private, max-age=60", first.header("Cache-Control"))

        clock.advance(20_500)
        val later = getStatus()
        assertEquals("private, max-age=39", later.header("Cache-Control"))
        assertEquals(1, store.hits.get())
    }

    @Test
    fun `100 signed-in callers waiting together, then 100 more over the minute, cause one health request`() {
        val release = CountDownLatch(1)
        cache.beforeClaim = { release.await() }
        try {
            val calls = List(100) { getStatusLater() }
            eventually("100 requests wait on one check") { monitor.callersWaiting() == 100 }
            assertEquals(0, store.hits.get())
            release.countDown()
            val answers = calls.map { it.get(10, TimeUnit.SECONDS) }
            assertTrue(answers.all { it.status == 200 && it.state() == "on" && it.checkedAt() == START })
            assertEquals(1, store.hits.get())
        } finally {
            release.countDown()
        }

        repeat(100) {
            clock.advance(590)
            assertEquals(START, getStatus().checkedAt())
        }
        assertEquals(1, store.hits.get())

        clock.advance(1_000)
        assertEquals(START.plusSeconds(60), getStatus().checkedAt())
        assertEquals(2, store.hits.get())
    }

    @Test
    fun `a store answering an error page is off, and on again at the first check after a minute`() {
        store.mode = FakeStoreServer.Mode.DOWN
        assertEquals("off", getStatus().state())
        store.mode = FakeStoreServer.Mode.ON
        clock.advance(30_000)
        assertEquals("off", getStatus().state())
        clock.advance(30_000)
        assertEquals("on", getStatus().state())
        assertEquals(2, store.hits.get())
    }

    @Test
    fun `a store that never answers is off at the app's 3 s timeout, and is hung up on at once`() {
        store.mode = FakeStoreServer.Mode.HANG
        val call = getStatusLater()
        store.awaitRequest()
        eventually("the request waits on the check") { monitor.callersWaiting() == 1 }
        assertEquals(listOf(Duration.ofSeconds(3)), storeClient.healthTimeouts)
        assertEquals(listOf(3L, 3L, 6L), timer.asked().map { it.seconds }.sorted())
        assertFalse(call.isDone)

        clock.advance(3_000)
        val fired = System.nanoTime()
        timer.fire(Duration.ofSeconds(3))
        val response = call.get(5, TimeUnit.SECONDS)
        assertEquals("off", response.state())
        assertEquals(START.plusSeconds(3), response.checkedAt())
        assertEquals("private, max-age=60", response.header("Cache-Control"))
        store.awaitHangUp()
        val tookMs = (System.nanoTime() - fired) / 1_000_000
        assertTrue(tookMs < 2_000, "the store's connection stayed open $tookMs ms after the timeout")
        assertEquals(1, store.hits.get())
    }

    @Test
    fun `a cache that fails or hangs answers 500 with no private caching, and the log says why`(output: CapturedOutput) {
        cache.beforeRead = { throw IllegalStateException("KV unavailable") }
        val failed = getStatus()
        assertEquals(500, failed.status)
        assertEquals("internal", failed.errorCode())
        assertEquals("no-store", failed.header("Cache-Control"))
        assertFalse("KV" in failed.text, failed.text)
        assertTrue("KV unavailable" in output.all)

        cache.reset()
        val hung = CountDownLatch(1)
        cache.beforeClaim = {
            hung.countDown()
            CountDownLatch(1).await()
        }
        val call = getStatusLater()
        assertTrue(hung.await(5, TimeUnit.SECONDS))
        eventually("the request waits on the check") { monitor.callersWaiting() == 1 }
        timer.fire(Duration.ofSeconds(6))
        val timedOut = call.get(5, TimeUnit.SECONDS)
        assertEquals(500, timedOut.status)
        assertEquals("internal", timedOut.errorCode())
        assertEquals("no-store", timedOut.header("Cache-Control"))
        val timeoutLines = output.all.lines().filter { "Refreshing the status took longer than 6000 ms." in it }
        assertEquals(1, timeoutLines.size, "logged once, not again as its own cause")
        assertEquals(0, store.hits.get())
    }
}
