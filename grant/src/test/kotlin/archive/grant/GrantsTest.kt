package archive.grant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GrantsTest {
    @Test
    fun `each action has a short lifetime and a wire name`() {
        for (action in GrantAction.entries) {
            assertTrue(action.ttlSeconds in 1..3600, action.name)
            assertEquals(action, GrantAction.fromWire(action.wire))
        }
        assertEquals(listOf("upload", "complete", "view", "delete"), GrantAction.entries.map { it.wire })
        assertNull(GrantAction.fromWire("admin"))
    }

    @Test
    fun `key variables take literal newlines and treat blank as unset`() {
        assertEquals("-----BEGIN-----\nabc\n-----END-----", Grants.pemFromEnv("-----BEGIN-----\\nabc\\n-----END-----"))
        assertNull(Grants.pemFromEnv(null))
        assertNull(Grants.pemFromEnv("  "))
    }

    @Test
    fun `claims of the wrong shape can't be built, so they can't be signed`() {
        val envelope = GrantFixtures.envelope(GrantAction.VIEW)
        val attempts = listOf(
            { ViewGrant(envelope, GrantFixtures.ASSET_ID, "../../etc/passwd", "a.jpg") },
            { ViewGrant(envelope, "not-a-uuid", GrantFixtures.BLOB_ID, "a.jpg") },
            { ViewGrant(envelope, GrantFixtures.ASSET_ID, GrantFixtures.BLOB_ID, "") },
            { UploadGrant(envelope, GrantFixtures.UPLOAD_ID, GrantFixtures.FOLDER_ID, 0, "image/heic") },
            { CompleteGrant(envelope, "x") },
            { DeleteGrant(envelope, GrantFixtures.BLOB_ID.uppercase()) },
            { envelope.copy(sub = "") },
            { envelope.copy(jti = "short") },
            { envelope.copy(exp = -1) },
        )
        for (attempt in attempts) {
            assertFailsWith<IllegalArgumentException> { attempt() }
        }
    }
}
