package archive.grant

import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.time.Instant
import java.util.Base64

/** Why a grant was refused. The store logs it (never the token) and answers 401 grant_refused. */
enum class GrantProblem {
    /** Not three base64url parts holding JSON objects, or too long. */
    MALFORMED,

    /** The header is not exactly {"alg":"EdDSA"}. */
    HEADER,
    SIGNATURE,

    /** A claim is missing, of the wrong type or out of its range. */
    CLAIMS,
    ISSUER,
    AUDIENCE,
    EXPIRED,

    /** iat is later than the checker's clock, beyond the tolerance. */
    ISSUED_LATER,

    /** exp - iat is not within the action's TTL. */
    LIFETIME,

    /** A grant for another action than the one asked for. */
    WRONG_ACTION,

    /** A good grant for another upload or blob than the one in the path (the store's routes check this). */
    OTHER_ID,
}

/** detail names claims and times only, never a token or a claim's text. iat: the grant's, once its signature is known good. */
class GrantRefusal(val problem: GrantProblem, val detail: String, val iat: Long? = null) : Exception(detail)

/**
 * JWS compact serialization with Ed25519 (RFC 7515, RFC 8037):
 * base64url(header) "." base64url(payload) "." base64url(signature), where
 * the header is exactly {"alg":"EdDSA"}.
 */
object GrantJws {
    const val MAX_TOKEN_LENGTH = 4096

    private val HEADER = """{"alg":"${Grants.ALGORITHM}"}""".toByteArray()
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()
    private val BASE64URL = Regex("^[A-Za-z0-9_-]+$")
    private val json: JsonMapper = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    fun sign(claims: GrantClaims, key: PrivateKey): String {
        val signingInput = encoder.encodeToString(HEADER) + "." + encoder.encodeToString(json.writeValueAsBytes(toJson(claims)))
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key)
        signer.update(signingInput.toByteArray(Charsets.US_ASCII))
        return signingInput + "." + encoder.encodeToString(signer.sign())
    }

    /**
     * The claims of a token whose header and signature check out and whose
     * claims have the right shapes. Times, issuer, audience and action are
     * GrantChecker's.
     */
    fun open(token: String, key: PublicKey): GrantClaims {
        if (token.length > MAX_TOKEN_LENGTH) {
            throw GrantRefusal(GrantProblem.MALFORMED, "longer than $MAX_TOKEN_LENGTH characters")
        }
        val parts = token.split('.')
        if (parts.size != 3) {
            throw GrantRefusal(GrantProblem.MALFORMED, "not three parts")
        }
        val header = readObject(decode(parts[0], "header"), "header")
        if (header.size() != 1 || header.get("alg")?.takeIf { it.isString }?.stringValue() != Grants.ALGORITHM) {
            throw GrantRefusal(GrantProblem.HEADER, "the header is not exactly alg ${Grants.ALGORITHM}")
        }
        val signature = decode(parts[2], "signature")
        if (!verifies(key, "${parts[0]}.${parts[1]}", signature)) {
            throw GrantRefusal(GrantProblem.SIGNATURE, "the signature doesn't match the key")
        }
        return fromJson(readObject(decode(parts[1], "payload"), "payload"))
    }

    /** The JDK throws for a signature that isn't 64 bytes; that is a no too. */
    private fun verifies(key: PublicKey, signingInput: String, signature: ByteArray): Boolean = try {
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(key)
        verifier.update(signingInput.toByteArray(Charsets.US_ASCII))
        verifier.verify(signature)
    } catch (_: GeneralSecurityException) {
        false
    }

    /** Only the canonical unpadded form, so one grant has one spelling. */
    private fun decode(part: String, what: String): ByteArray {
        val bytes = if (BASE64URL.matches(part)) runCatching { decoder.decode(part) }.getOrNull() else null
        if (bytes == null || encoder.encodeToString(bytes) != part) {
            throw GrantRefusal(GrantProblem.MALFORMED, "the $what is not base64url")
        }
        return bytes
    }

    private fun readObject(bytes: ByteArray, what: String): JsonNode {
        val node = try {
            json.readTree(bytes)
        } catch (_: JacksonException) {
            null
        }
        if (node == null || !node.isObject) {
            throw GrantRefusal(GrantProblem.MALFORMED, "the $what is not a JSON object")
        }
        return node
    }

    private fun toJson(claims: GrantClaims): Map<String, Any> {
        val envelope = claims.envelope
        val registered = linkedMapOf<String, Any>(
            "iss" to envelope.iss,
            "aud" to envelope.aud,
            "sub" to envelope.sub,
            "jti" to envelope.jti,
            "iat" to envelope.iat,
            "exp" to envelope.exp,
            "act" to claims.action.wire,
        )
        return registered + when (claims) {
            is UploadGrant -> linkedMapOf("uploadId" to claims.uploadId, "folderId" to claims.folderId, "size" to claims.size, "mime" to claims.mime)
            is CompleteGrant -> linkedMapOf("uploadId" to claims.uploadId)
            is ViewGrant -> linkedMapOf("assetId" to claims.assetId, "blobId" to claims.blobId, "filename" to claims.filename)
            is DeleteGrant -> linkedMapOf("blobId" to claims.blobId)
        }
    }

    /** Claims this format doesn't know are left alone; the ones it knows must have their shapes. */
    private fun fromJson(node: JsonNode): GrantClaims = try {
        val envelope = GrantEnvelope(
            iss = node.text("iss"),
            aud = node.text("aud"),
            sub = node.text("sub"),
            jti = node.text("jti"),
            iat = node.long("iat"),
            exp = node.long("exp"),
        )
        when (GrantAction.fromWire(node.text("act"))) {
            GrantAction.UPLOAD -> UploadGrant(envelope, node.text("uploadId"), node.text("folderId"), node.long("size"), node.text("mime"))
            GrantAction.COMPLETE -> CompleteGrant(envelope, node.text("uploadId"))
            GrantAction.VIEW -> ViewGrant(envelope, node.text("assetId"), node.text("blobId"), node.text("filename"))
            GrantAction.DELETE -> DeleteGrant(envelope, node.text("blobId"))
            null -> throw IllegalArgumentException("act is not a grant action")
        }
    } catch (problem: IllegalArgumentException) {
        throw GrantRefusal(GrantProblem.CLAIMS, problem.message ?: "a claim has the wrong shape")
    }

    private fun JsonNode.text(claim: String): String =
        get(claim)?.takeIf { it.isString }?.stringValue() ?: throw IllegalArgumentException("$claim must be a string")

    private fun JsonNode.long(claim: String): Long =
        get(claim)?.takeIf { it.isIntegralNumber && it.canConvertToLong() }?.longValue()
            ?: throw IllegalArgumentException("$claim must be an integer")
}

/**
 * Checks grants against the api's public key: GrantJws.open, then iss, aud,
 * exp and iat with the clock tolerance, the action, and that the grant lives
 * no longer than its action's TTL.
 */
class GrantChecker(private val key: PublicKey) {
    fun check(token: String, action: GrantAction, now: Instant): GrantClaims {
        val claims = GrantJws.open(token, key)
        val envelope = claims.envelope
        val at = now.epochSecond
        val tolerance = Grants.CLOCK_TOLERANCE_SECONDS
        when {
            envelope.iss != Grants.ISSUER -> throw GrantRefusal(GrantProblem.ISSUER, "iss is not ${Grants.ISSUER}")
            envelope.aud != Grants.AUDIENCE -> throw GrantRefusal(GrantProblem.AUDIENCE, "aud is not ${Grants.AUDIENCE}")
            at >= envelope.exp + tolerance -> throw GrantRefusal(GrantProblem.EXPIRED, "expired", envelope.iat)
            envelope.iat > at + tolerance -> throw GrantRefusal(GrantProblem.ISSUED_LATER, "issued later than now", envelope.iat)
            claims.action != action ->
                throw GrantRefusal(GrantProblem.WRONG_ACTION, "a ${claims.action.wire} grant, not ${action.wire}")
            envelope.exp - envelope.iat !in 1..action.ttlSeconds ->
                throw GrantRefusal(GrantProblem.LIFETIME, "exp - iat is not 1 to ${action.ttlSeconds} s")
        }
        return claims
    }
}
