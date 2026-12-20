package archive.grant

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock tests move by hand, for the api's tests and the store's. */
class TestClock(@Volatile var now: Instant = GrantFixtures.NOW) : Clock() {
    fun advance(by: Duration) {
        now = now.plus(by)
    }

    fun advance(millis: Long) = advance(Duration.ofMillis(millis))

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this
}
