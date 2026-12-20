package archive.grant

import archive.grant.GrantFixtures.BLOB_ID
import archive.grant.GrantFixtures.fields
import archive.grant.GrantFixtures.pair
import archive.grant.GrantFixtures.signed
import archive.grant.GrantFixtures.token
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class GrantJwsTest {
    private fun refused(token: String, problem: GrantProblem? = null, why: String = token.take(80)): GrantRefusal {
        val refusal = assertFailsWith<GrantRefusal>(why) { GrantJws.open(token, pair.public) }
        if (problem != null) {
            assertEquals(problem, refusal.problem, why)
        }
        return refusal
    }

    @Test
    fun `a signed grant opens to the same claims, for every action`() {
        for (action in GrantAction.entries) {
            val claims = GrantFixtures.claims(action)
            assertEquals(claims, GrantJws.open(GrantJws.sign(claims, pair.private), pair.public))
        }
    }

    @Test
    fun `the header is exactly alg EdDSA and the payload only the action's claims`() {
        val view = token(GrantAction.VIEW)
        assertEquals("""{"alg":"EdDSA"}""", String(Base64.getUrlDecoder().decode(view.substringBefore('.'))))
        assertEquals(
            listOf("iss", "aud", "sub", "jti", "iat", "exp", "act", "assetId", "blobId", "filename"),
            GrantFixtures.decodePayload(view).keys.toList(),
        )
        val upload = GrantFixtures.decodePayload(token(GrantAction.UPLOAD))
        assertEquals(listOf("uploadId", "folderId", "size", "mime"), upload.keys.drop(7))
        assertEquals(1234, upload["size"])
        assertEquals(listOf("uploadId"), GrantFixtures.decodePayload(token(GrantAction.COMPLETE)).keys.drop(7))
        assertEquals(listOf("blobId"), GrantFixtures.decodePayload(token(GrantAction.DELETE)).keys.drop(7))
    }

    @Test
    fun `only EdDSA - alg none, the same key under alg Ed25519, HMAC with the public key and extra headers are refused`() {
        val payload = fields(GrantAction.VIEW)
        refused("${GrantFixtures.encode(mapOf("alg" to "none"))}.${GrantFixtures.encode(payload)}.", GrantProblem.HEADER)
        refused(signed(payload, mapOf("alg" to "Ed25519")), GrantProblem.HEADER)
        refused(signed(payload, mapOf("alg" to "EdDSA", "typ" to "JWT")), GrantProblem.HEADER)
        refused(signed(payload, mapOf("alg" to "EdDSA", "crit" to listOf("x-archive"), "x-archive" to 1)), GrantProblem.HEADER)
        refused(signed(payload, mapOf("alg" to listOf("EdDSA"))), GrantProblem.HEADER)
        refused(signed(payload, "[]"), GrantProblem.MALFORMED)

        val input = "${GrantFixtures.encode(mapOf("alg" to "HS256"))}.${GrantFixtures.encode(payload)}"
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(GrantKeys.publicKeyPem(pair.public).toByteArray(), "HmacSHA256")) }
        refused("$input.${Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(input.toByteArray()))}", GrantProblem.HEADER)
    }

    @Test
    fun `another key, a payload changed after signing, or a signature of another length fails the signature`() {
        refused(token(GrantAction.VIEW, key = GrantFixtures.otherPair.private), GrantProblem.SIGNATURE)
        val (header, payload, signature) = token(GrantAction.VIEW).split('.')
        val otherBlob = GrantFixtures.encode(fields(GrantAction.VIEW, mapOf("blobId" to GrantFixtures.OTHER_BLOB_ID)))
        refused("$header.$otherBlob.$signature", GrantProblem.SIGNATURE)
        val good = Base64.getUrlDecoder().decode(signature)
        for (bytes in listOf(ByteArray(1), ByteArray(63), good.copyOf(63), good + 0.toByte(), good + good)) {
            val respelled = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            refused("$header.$payload.$respelled", GrantProblem.SIGNATURE, "a ${bytes.size}-byte signature")
        }
    }

    @Test
    fun `garbage, padded or non-canonical base64 and oversized tokens are refused`() {
        for (garbage in listOf("", "x", "a.b.c", "....", "%%%.%%%.%%%", "a.b.c.d", "a..c")) {
            refused(garbage, GrantProblem.MALFORMED, garbage)
        }
        val (header, payload, signature) = token(GrantAction.VIEW).split('.')
        refused("$header=.$payload.$signature", GrantProblem.MALFORMED)
        refused("$header.$payload.$signature=", GrantProblem.MALFORMED)
        refused("$header.$payload.${signature.dropLast(1)}/", GrantProblem.MALFORMED)
        // 64 bytes leave 4 unused bits in the last character: setting one spells the same signature another way.
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val last = alphabet.indexOf(signature.last())
        val respelled = signature.dropLast(1) + alphabet[(last and 0b110000) or 0b000001]
        assertEquals(Base64.getUrlDecoder().decode(signature).toList(), Base64.getUrlDecoder().decode(respelled).toList())
        refused("$header.$payload.$respelled", GrantProblem.MALFORMED)
        refused("$header.${"A".repeat(GrantJws.MAX_TOKEN_LENGTH)}.$signature", GrantProblem.MALFORMED)
    }

    @Test
    fun `claims of the wrong shape are refused, signature or not`() {
        val bad = listOf(
            GrantAction.VIEW to mapOf("blobId" to "../../etc/passwd"),
            GrantAction.VIEW to mapOf("blobId" to BLOB_ID.uppercase()),
            GrantAction.VIEW to mapOf("assetId" to "x"),
            GrantAction.VIEW to mapOf("assetId" to "ABCDEF00-0000-4000-8000-000000000001"),
            GrantAction.VIEW to mapOf("filename" to null),
            GrantAction.VIEW to mapOf("filename" to ""),
            GrantAction.VIEW to mapOf("filename" to "a\nb"),
            GrantAction.VIEW to mapOf("filename" to "x".repeat(256)),
            GrantAction.UPLOAD to mapOf("size" to 0),
            GrantAction.UPLOAD to mapOf("size" to -5),
            GrantAction.UPLOAD to mapOf("size" to 1.5),
            GrantAction.UPLOAD to mapOf("size" to "1234"),
            GrantAction.UPLOAD to mapOf("size" to java.math.BigInteger.TWO.pow(70)),
            GrantAction.UPLOAD to mapOf("mime" to ""),
            GrantAction.UPLOAD to mapOf("folderId" to null),
            GrantAction.COMPLETE to mapOf("uploadId" to "../x"),
            GrantAction.DELETE to mapOf("jti" to null),
            GrantAction.DELETE to mapOf("jti" to "short"),
            GrantAction.DELETE to mapOf("sub" to null),
            GrantAction.DELETE to mapOf("sub" to ""),
            GrantAction.DELETE to mapOf("exp" to null),
            GrantAction.DELETE to mapOf("iat" to null),
            GrantAction.DELETE to mapOf("iat" to 1.7e9),
            GrantAction.DELETE to mapOf("iat" to -1),
            GrantAction.DELETE to mapOf("exp" to Long.MAX_VALUE),
            GrantAction.DELETE to mapOf("aud" to listOf(Grants.AUDIENCE, "another-store")),
            GrantAction.DELETE to mapOf("act" to "admin"),
            GrantAction.DELETE to mapOf("act" to null),
        )
        for ((action, overrides) in bad) {
            refused(signed(fields(action, overrides)), GrantProblem.CLAIMS, "$action $overrides")
        }
        refused(signed(listOf(fields(GrantAction.DELETE))), GrantProblem.MALFORMED)
        val payload = GrantFixtures.encode(fields(GrantAction.DELETE)).let { String(Base64.getUrlDecoder().decode(it)) }
        refused(signed(payload.replace("{", """{"blobId":"${GrantFixtures.OTHER_BLOB_ID}","""), "{\"alg\":\"EdDSA\"}"), GrantProblem.MALFORMED)
        refused(signed("$payload {}", "{\"alg\":\"EdDSA\"}"), GrantProblem.MALFORMED)
    }

    @Test
    fun `a refusal never repeats the token or a claim's text`() {
        val token = signed(fields(GrantAction.VIEW, mapOf("blobId" to "../../secret-name")))
        val refusal = refused(token, GrantProblem.CLAIMS)
        assertEquals("blobId must be 32 lower-case hex characters", refusal.detail)
        for (part in token.split('.')) {
            assertFalse(part in refusal.detail)
        }
    }

    @Test
    fun `claims the format doesn't know are left alone`() {
        val claims = GrantJws.open(signed(fields(GrantAction.DELETE, mapOf("nbf" to 1, "note" to "x"))), pair.public)
        assertEquals(GrantFixtures.claims(GrantAction.DELETE), claims)
    }
}
