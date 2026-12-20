package archive.api.auth

import archive.api.auth.OidcFixtures.CLIENT_ID
import archive.api.auth.OidcFixtures.HEADER
import archive.api.auth.OidcFixtures.KID
import archive.api.auth.OidcFixtures.NONCE
import archive.api.auth.OidcFixtures.NOW
import archive.api.auth.OidcFixtures.NOW_SECONDS
import archive.api.auth.OidcFixtures.claims
import archive.api.auth.OidcFixtures.encode
import archive.api.auth.OidcFixtures.signed
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class IdTokenTest {
    private val issuer = "https://app.gahyki.com/api/oauth2"
    private val base64 = Base64.getUrlEncoder().withoutPadding()
    private val keys = mapOf<String, PublicKey>(KID to OidcFixtures.key.public)

    private fun verify(token: String, now: Instant = NOW, nonce: String = NONCE, keyFor: (String) -> PublicKey? = keys::get) =
        IdToken.verify(token, keyFor, issuer, CLIENT_ID, nonce, now)

    private fun refused(token: String, problem: IdTokenProblem, why: String = token.take(80), now: Instant = NOW): IdTokenRefusal {
        val refusal = assertFailsWith<IdTokenRefusal>(why) { verify(token, now) }
        assertEquals(problem, refusal.problem, why)
        return refusal
    }

    private fun token(overrides: Map<String, Any?> = emptyMap(), header: Any = HEADER) = signed(claims(issuer, overrides), header)

    @Test
    fun `a token the issuer signed opens to its claims`() {
        val claims = verify(token())
        assertEquals(OidcFixtures.SUB, claims.path("sub").asString())
        assertEquals(true, claims.path("email_verified").asBoolean())
        assertEquals("premium", claims.path(Oidc.ROLE_CLAIM).asString())
        verify(token(header = mapOf("alg" to "RS256", "kid" to KID)))
        verify(token(header = mapOf("kid" to KID, "typ" to "JWT", "alg" to "RS256")))
    }

    @Test
    fun `only RS256 with a kid - alg none, HMAC with the public key, crit and other header members are refused`() {
        val payload = claims(issuer)
        refused("${encode(mapOf("alg" to "none", "kid" to KID))}.${encode(payload)}.", IdTokenProblem.HEADER)
        for (header in listOf(
            mapOf("alg" to "RS512", "kid" to KID),
            mapOf("alg" to "PS256", "kid" to KID),
            mapOf("alg" to "rs256", "kid" to KID),
            mapOf("alg" to listOf("RS256"), "kid" to KID),
            mapOf("alg" to "RS256"),
            mapOf("alg" to "RS256", "kid" to ""),
            mapOf("alg" to "RS256", "kid" to 1),
            mapOf("alg" to "RS256", "kid" to KID, "typ" to "at+jwt"),
            mapOf("alg" to "RS256", "kid" to KID, "typ" to "jwt"),
            mapOf("alg" to "RS256", "kid" to KID, "crit" to listOf("exp"), "exp" to 1),
            mapOf("alg" to "RS256", "kid" to KID, "jku" to "https://evil.example/jwks"),
            mapOf("alg" to "RS256", "kid" to KID, "x5u" to "https://evil.example/cert"),
            mapOf("alg" to "RS256", "kid" to KID, "jwk" to OidcFixtures.jwk(OidcFixtures.otherKey.public as RSAPublicKey)),
            mapOf("alg" to "RS256", "kid" to KID, "cty" to "JWT"),
        )) {
            refused(signed(payload, header), IdTokenProblem.HEADER, header.toString())
        }
        refused(signed(payload, "[]"), IdTokenProblem.MALFORMED)

        for (alg in listOf("HS256", "RS256")) {
            val input = "${encode(mapOf("alg" to alg, "kid" to KID))}.${encode(payload)}"
            val publicKeyBytes = OidcFixtures.key.public.encoded
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(publicKeyBytes, "HmacSHA256")) }
            val problem = if (alg == "HS256") IdTokenProblem.HEADER else IdTokenProblem.SIGNATURE
            refused("$input.${base64.encodeToString(mac.doFinal(input.toByteArray()))}", problem, alg)
        }
    }

    @Test
    fun `an unknown kid, another key, a flipped bit or a changed payload fails`() {
        refused(token(header = mapOf("alg" to "RS256", "kid" to "another-key")), IdTokenProblem.UNKNOWN_KEY)
        refused(signed(claims(issuer), key = OidcFixtures.otherKey.private), IdTokenProblem.SIGNATURE)
        val (header, payload, signature) = token().split('.')
        val bytes = Base64.getUrlDecoder().decode(signature)
        for (index in listOf(0, bytes.size / 2, bytes.size - 1)) {
            val flipped = bytes.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            refused("$header.$payload.${base64.encodeToString(flipped)}", IdTokenProblem.SIGNATURE, "byte $index")
        }
        for (cut in listOf(ByteArray(1), bytes.copyOf(bytes.size - 1), bytes + 0.toByte())) {
            refused("$header.$payload.${base64.encodeToString(cut)}", IdTokenProblem.SIGNATURE, "${cut.size} bytes")
        }
        val otherSub = encode(claims(issuer, mapOf("sub" to "user_456")))
        refused("$header.$otherSub.$signature", IdTokenProblem.SIGNATURE)
        val ecKey = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().public
        assertFailsWith<IdTokenRefusal> { verify(token(), keyFor = { ecKey }) }.also { assertEquals(IdTokenProblem.UNKNOWN_KEY, it.problem) }
    }

    @Test
    fun `aud is the client id, or a list of only it, and azp if there is the client id`() {
        verify(token(mapOf("aud" to listOf(CLIENT_ID))))
        verify(token(mapOf("aud" to listOf(CLIENT_ID), "azp" to CLIENT_ID)))
        for (aud in listOf("another-app", "Archive", listOf(CLIENT_ID, "another-app"), listOf("another-app"), emptyList<String>(), listOf(listOf(CLIENT_ID)), 1, null)) {
            refused(token(mapOf("aud" to aud)), IdTokenProblem.AUDIENCE, aud.toString())
        }
        refused(token(mapOf("azp" to "another-app")), IdTokenProblem.AUDIENCE)
        refused(token(mapOf("azp" to listOf(CLIENT_ID))), IdTokenProblem.AUDIENCE)
    }

    @Test
    fun `iss must be the issuer exactly`() {
        for (iss in listOf("$issuer/", "https://app.gahyki.com", "https://APP.gahyki.com/api/oauth2", "https://evil.example/api/oauth2", listOf(issuer), null)) {
            refused(token(mapOf("iss" to iss)), IdTokenProblem.ISSUER, iss.toString())
        }
    }

    @Test
    fun `exp and iat hold within 60 seconds of the clock`() {
        val exp = NOW_SECONDS + 300
        verify(token(), now = Instant.ofEpochSecond(exp + 59))
        refused(token(), IdTokenProblem.EXPIRED, now = Instant.ofEpochSecond(exp + 60))
        verify(token(mapOf("iat" to NOW_SECONDS + 60)))
        refused(token(mapOf("iat" to NOW_SECONDS + 61)), IdTokenProblem.ISSUED_LATER)
        for (claim in listOf("exp", "iat")) {
            for (bad in listOf(null, "1797000000", 1.7e9, BigInteger.TWO.pow(70), true)) {
                refused(token(mapOf(claim to bad)), IdTokenProblem.CLAIMS, "$claim $bad")
            }
        }
    }

    @Test
    fun `nonce must be the one sent`() {
        for (nonce in listOf("another-nonce", NONCE.uppercase(), "$NONCE ", listOf(NONCE), null)) {
            refused(token(mapOf("nonce" to nonce)), IdTokenProblem.NONCE, nonce.toString())
        }
        assertFailsWith<IdTokenRefusal> { verify(token(), nonce = "another-nonce") }.also { assertEquals(IdTokenProblem.NONCE, it.problem) }
    }

    @Test
    fun `garbage, padded or non-canonical base64url, duplicate claims and oversized tokens are refused`() {
        for (garbage in listOf("", "x", "a.b", "a.b.c.d", "....", "%%%.%%%.%%%", "a..c")) {
            refused(garbage, IdTokenProblem.MALFORMED, garbage)
        }
        val (header, payload, signature) = token().split('.')
        refused("$header=.$payload.$signature", IdTokenProblem.MALFORMED)
        refused("$header.$payload=.$signature", IdTokenProblem.MALFORMED)
        refused("$header.$payload.$signature=", IdTokenProblem.MALFORMED)
        refused("$header.$payload.${signature.dropLast(1)}/", IdTokenProblem.MALFORMED)
        // A 256-byte signature leaves 4 unused bits in the last character: setting one spells the same signature another way.
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val respelled = signature.dropLast(1) + alphabet[alphabet.indexOf(signature.last()) xor 1]
        assertEquals(Base64.getUrlDecoder().decode(signature).toList(), Base64.getUrlDecoder().decode(respelled).toList())
        refused("$header.$payload.$respelled", IdTokenProblem.MALFORMED)
        refused("$header.${"A".repeat(IdToken.MAX_LENGTH)}.$signature", IdTokenProblem.MALFORMED)

        val json = String(Base64.getUrlDecoder().decode(payload))
        refused(signed(json.replaceFirst("{", """{"sub":"user_456","""), HEADER), IdTokenProblem.MALFORMED)
        refused(signed("$json {}", HEADER), IdTokenProblem.MALFORMED)
        refused(signed("[]", HEADER), IdTokenProblem.MALFORMED)
        refused(signed(claims(issuer), """{"alg":"RS256","kid":"$KID","kid":"another-key"}"""), IdTokenProblem.MALFORMED)
    }

    @Test
    fun `a refusal never repeats the token or a claim's text`() {
        val marker = "fake-marker-0123456789"
        val tokens = listOf(
            token(mapOf("nonce" to marker)),
            token(mapOf("iss" to "https://$marker.example")),
            token(mapOf("aud" to marker)),
            token(header = mapOf("alg" to "RS256", "kid" to marker)),
        )
        for (token in tokens) {
            val refusal = assertFailsWith<IdTokenRefusal> { verify(token) }
            assertFalse(marker in refusal.detail || token.split('.').any { it in refusal.detail }, refusal.detail)
        }
    }
}
