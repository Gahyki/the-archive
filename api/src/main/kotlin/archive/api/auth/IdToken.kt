package archive.api.auth

import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.security.GeneralSecurityException
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Instant

/** Why an ID token was refused. The detail names checks only, never the token or a claim's text. */
enum class IdTokenProblem {
    /** Not three canonical base64url parts holding JSON objects, or too long. */
    MALFORMED,

    /** The header is not exactly alg RS256 and a kid, with typ JWT at most. */
    HEADER,

    /** No key of the issuer's has this kid. */
    UNKNOWN_KEY,
    SIGNATURE,

    /** exp or iat is missing or not an integer. */
    CLAIMS,
    ISSUER,
    AUDIENCE,
    EXPIRED,

    /** iat is later than now, beyond the clock skew. */
    ISSUED_LATER,
    NONCE,
}

class IdTokenRefusal(val problem: IdTokenProblem, val detail: String) : Exception(detail)

/**
 * Checks an ID token the way OpenID Connect Core says, for a provider that
 * signs with RS256, on the JDK's own RSA: the header, the signature with the
 * issuer's key for its kid, then iss, aud, exp and iat (60 s clock skew) and
 * nonce.
 */
object IdToken {
    const val MAX_LENGTH = 8192
    const val CLOCK_SKEW_SECONDS = 60L
    const val ALGORITHM = "RS256"

    private val HEADER_MEMBERS = setOf("alg", "kid", "typ")

    /** The claims of a token that passes every check. keyFor gives the issuer's key for a kid, or null when it has none. */
    fun verify(token: String, keyFor: (String) -> PublicKey?, issuer: String, clientId: String, nonce: String, now: Instant): ObjectNode {
        if (token.length > MAX_LENGTH) {
            throw IdTokenRefusal(IdTokenProblem.MALFORMED, "longer than $MAX_LENGTH characters")
        }
        val parts = token.split('.')
        if (parts.size != 3) {
            throw IdTokenRefusal(IdTokenProblem.MALFORMED, "not three parts")
        }
        val header = readObject(decode(parts[0], "header"), "header")
        val payload = decode(parts[1], "payload")
        val kid = header.text("kid")
        if (!HEADER_MEMBERS.containsAll(header.propertyNames()) ||
            header.text("alg") != ALGORITHM ||
            kid.isNullOrEmpty() ||
            (header.has("typ") && header.text("typ") != "JWT")
        ) {
            throw IdTokenRefusal(IdTokenProblem.HEADER, "the header is not exactly alg $ALGORITHM and a kid, with typ JWT at most")
        }
        val signature = decode(parts[2], "signature")
        val key = keyFor(kid) as? RSAPublicKey ?: throw IdTokenRefusal(IdTokenProblem.UNKNOWN_KEY, "no key of the issuer's has this kid")
        if (!verifies(key, "${parts[0]}.${parts[1]}", signature)) {
            throw IdTokenRefusal(IdTokenProblem.SIGNATURE, "the signature doesn't match the key")
        }
        val claims = readObject(payload, "payload")
        val at = now.epochSecond
        val exp = claims.long("exp")
        val iat = claims.long("iat")
        when {
            claims.text("iss") != issuer -> throw IdTokenRefusal(IdTokenProblem.ISSUER, "iss is not the issuer")
            !isAudience(claims, clientId) -> throw IdTokenRefusal(IdTokenProblem.AUDIENCE, "aud is not the client id alone")
            at >= exp + CLOCK_SKEW_SECONDS -> throw IdTokenRefusal(IdTokenProblem.EXPIRED, "expired")
            iat > at + CLOCK_SKEW_SECONDS -> throw IdTokenRefusal(IdTokenProblem.ISSUED_LATER, "issued later than now")
            !sameText(claims.text("nonce"), nonce) -> throw IdTokenRefusal(IdTokenProblem.NONCE, "nonce is not the one sent")
        }
        return claims
    }

    /** aud is the client id, or a list of just it; azp, if there, is the client id too. */
    private fun isAudience(claims: ObjectNode, clientId: String): Boolean {
        val aud = claims.get("aud")
        val single = when {
            aud == null -> null
            aud.isString -> aud
            aud.isArray && aud.size() == 1 -> aud.get(0)
            else -> null
        }
        val azp = claims.get("azp")
        return single?.takeIf { it.isString }?.stringValue() == clientId && (azp == null || claims.text("azp") == clientId)
    }

    /** The JDK throws for a signature of the wrong length; that is a no too. */
    private fun verifies(key: RSAPublicKey, signingInput: String, signature: ByteArray): Boolean = try {
        val verifier = Signature.getInstance("SHA256withRSA")
        verifier.initVerify(key)
        verifier.update(signingInput.toByteArray(Charsets.US_ASCII))
        verifier.verify(signature)
    } catch (_: GeneralSecurityException) {
        false
    }

    /** Only the canonical unpadded form, so one token has one spelling. */
    private fun decode(part: String, what: String): ByteArray =
        canonicalBase64url(part) ?: throw IdTokenRefusal(IdTokenProblem.MALFORMED, "the $what is not base64url")

    private fun readObject(bytes: ByteArray, what: String): ObjectNode {
        val node = try {
            strictJson.readTree(bytes)
        } catch (_: JacksonException) {
            null
        }
        return node as? ObjectNode ?: throw IdTokenRefusal(IdTokenProblem.MALFORMED, "the $what is not a JSON object")
    }

    private fun JsonNode.long(claim: String): Long =
        get(claim)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
            ?: throw IdTokenRefusal(IdTokenProblem.CLAIMS, "$claim must be an integer")
}
