package archive.api.auth

import archive.api.testing.TestJson
import tools.jackson.databind.node.ObjectNode
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SealedCookieTest {
    private val secret = ByteArray(32) { (it * 5 + 3).toByte() }
    private val otherSecret = ByteArray(32) { (it * 11 + 2).toByte() }
    private val session = SealedCookie(secret, "session", "__Host-archive-session")
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    private val payload: ObjectNode = TestJson.mapper.createObjectNode().apply {
        put("sub", "user_123")
        put("email", "premium@example.com")
        put("role", "premium")
        put("refreshToken", "fake-refresh-token")
        put("signedInAt", 1_797_000_000L)
    }

    @Test
    fun `a sealed value opens to the same payload, and each seal is spelled differently`() {
        val sealed = session.seal(payload)
        assertEquals(payload.toString(), session.open(sealed).toString())
        assertTrue(Regex("^[A-Za-z0-9_-]+$").matches(sealed), "only cookie-safe characters")
        assertTrue("fake-refresh-token" !in String(decoder.decode(sealed), Charsets.ISO_8859_1))
        assertNotEquals(sealed, session.seal(payload))
        assertEquals(SealedCookie.VERSION, decoder.decode(sealed)[0])
    }

    @Test
    fun `any changed byte, a cut value or extra bytes open to nothing`() {
        val bytes = decoder.decode(session.seal(payload))
        for (index in bytes.indices) {
            val changed = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            assertNull(session.open(encoder.encodeToString(changed)), "byte $index")
        }
        for (cut in listOf(bytes.copyOf(bytes.size - 1), bytes.copyOf(29), bytes.copyOf(28), bytes.copyOf(1), bytes + 0.toByte())) {
            assertNull(session.open(encoder.encodeToString(cut)), "${cut.size} bytes")
        }
    }

    @Test
    fun `another secret, another cookie name or the other purpose open to nothing`() {
        val sealed = session.seal(payload)
        assertNull(SealedCookie(otherSecret, "session", "__Host-archive-session").open(sealed))
        assertNull(SealedCookie(secret, "session", "archive-session").open(sealed))
        assertNull(SealedCookie(secret, "session", "__Host-archive-signin").open(sealed))
        assertNull(SealedCookie(secret, "state", "__Host-archive-session").open(sealed))
        assertEquals(payload.toString(), SealedCookie(secret, "session", "__Host-archive-session").open(sealed).toString())
    }

    @Test
    fun `a value of another version opens to nothing, even with the rest intact`() {
        val bytes = decoder.decode(session.seal(payload))
        for (version in listOf(0, 2, 0x81)) {
            val other = bytes.copyOf().also { it[0] = version.toByte() }
            assertNull(session.open(encoder.encodeToString(other)), "version $version")
        }
    }

    @Test
    fun `garbage, padded, non-canonical or overlong values open to nothing`() {
        val sealed = session.seal(payload)
        for (value in listOf(null, "", "x", "%%%", "a.b", "$sealed=", " $sealed", "$sealed ", sealed.dropLast(1) + "+", "A".repeat(SealedCookie.MAX_VALUE_LENGTH + 1))) {
            assertNull(session.open(value), value?.take(40))
        }
        // A length that isn't a multiple of 3 leaves unused bits in the last character: setting one spells the same bytes another way.
        val uneven = generateSequence(0) { it + 1 }
            .map { session.seal(payload.deepCopy().put("pad", "x".repeat(it))) }
            .first { decoder.decode(it).size % 3 != 0 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val respelled = uneven.dropLast(1) + alphabet[alphabet.indexOf(uneven.last()) xor 1]
        assertEquals(decoder.decode(uneven).toList(), decoder.decode(respelled).toList())
        assertNotNull(session.open(uneven))
        assertNull(session.open(respelled))
    }

    @Test
    fun `a session secret under 32 bytes is refused`() {
        assertFailsWith<IllegalArgumentException> { SealedCookie(ByteArray(31), "session", "archive-session") }
    }
}
