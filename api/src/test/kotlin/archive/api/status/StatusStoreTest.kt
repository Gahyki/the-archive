package archive.api.status

import archive.api.contract.StatusState
import archive.api.storeclient.HttpStoreClient
import archive.api.testing.TestJson
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Clock
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The monitor with the real store client, against a store on loopback. The
 * client ends a hung call by itself, so SystemStatusTimerTest covers the
 * monitor's own timer.
 */
@ExtendWith(OutputCaptureExtension::class)
class StatusStoreTest {
    private fun monitor(storeUrl: String, timeout: Duration = StatusMonitor.CHECK_TIMEOUT): StatusMonitor {
        val store = HttpStoreClient(storeUrl, storeUrl, TestJson.mapper)
        val clock = Clock.systemUTC()
        return StatusMonitor(MemoryStatusCache(clock), store::health, clock, timeout)
    }

    @Test
    fun `a store that answers health is on, and an error page is off`(output: CapturedOutput) {
        FakeStoreServer().use { store ->
            assertEquals(StatusState.ON, monitor(store.url).current().state)
            store.mode = FakeStoreServer.Mode.DOWN
            assertEquals(StatusState.OFF, monitor(store.url).current().state)
            assertEquals(2, store.hits.get())
            assertEquals(listOf("$FAILED_CHECK reason=\"The store answered 502.\" httpStatus=502"), failedCheckLines(output))
        }
    }

    @Test
    fun `nothing listening at the store's address is off, and the log doesn't name the address`(output: CapturedOutput) {
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(StatusState.OFF, monitor("http://127.0.0.1:$closedPort").current().state)
        assertEquals(listOf("$FAILED_CHECK reason=\"The store did not answer.\" httpStatus=none"), failedCheckLines(output))
        assertFalse("127.0.0.1:$closedPort" in output.all, output.all)
    }

    @Test
    fun `a store that takes the connection but never answers is off at the timeout, and is hung up on`() {
        FakeStoreServer().use { store ->
            assertEquals(StatusState.ON, monitor(store.url).current().state, "a first call, so class loading isn't timed")
            store.mode = FakeStoreServer.Mode.HANG
            val hanging = monitor(store.url, Duration.ofMillis(100))
            val started = System.nanoTime()
            assertEquals(StatusState.OFF, hanging.current().state)
            val took = (System.nanoTime() - started) / 1_000_000
            assertTrue(took in 90..<2_000, "answered after $took ms")
            assertEquals(2, store.hits.get())
            store.awaitHangUp()
        }
    }
}
