package archive.api.auth

import archive.api.testing.RequiresDatabase
import archive.api.testing.TestDatabase
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * The app passes HOST to the sign-in picker: an api bound off loopback signs
 * nobody in, ARCHIVE_DEV_ACCOUNT or not. MOCK starts no server, so nothing
 * listens on 0.0.0.0.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = [
        "HOST=0.0.0.0",
        "ARCHIVE_DEV_ACCOUNT=owner@example.com:owner",
        "ARCHIVE_OIDC_ISSUER=",
        "ARCHIVE_OIDC_CLIENT_ID=",
        "ARCHIVE_OIDC_CLIENT_SECRET=",
        "ARCHIVE_OIDC_REDIRECT_URL=",
        "ARCHIVE_SESSION_SECRET=",
        "ARCHIVE_GRANT_PRIVATE_KEY=",
    ],
)
@ExtendWith(RequiresDatabase::class)
class OffLoopbackWiringTest(@Autowired private val resolver: AccountResolver) {
    @Test
    fun `an api bound off loopback signs nobody in`() {
        assertSame(RefuseEveryone, resolver)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun database(registry: DynamicPropertyRegistry) {
            registry.add("DATABASE_URL") { TestDatabase.fresh() }
        }
    }
}
