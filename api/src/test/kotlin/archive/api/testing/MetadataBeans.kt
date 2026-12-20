package archive.api.testing

import archive.grant.TestClock
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary

/** The seams the metadata HTTP tests replace: a clock they move, recorded grants, a store in memory. */
@TestConfiguration(proxyBeanMethods = false)
class MetadataBeans {
    @Bean
    @Primary
    fun testClock() = TestClock(MetadataHttpTest.START)

    @Bean
    @Primary
    fun fakeGrants(clock: TestClock) = FakeGrants(clock)

    @Bean
    @Primary
    fun fakeStore(grants: FakeGrants) = FakeStore(grants)
}
