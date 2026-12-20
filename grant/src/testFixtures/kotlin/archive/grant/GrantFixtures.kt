package archive.grant

import tools.jackson.databind.json.JsonMapper
import java.security.PrivateKey
import java.security.Signature
import java.time.Instant
import java.util.Base64

/** Claims and hand-made tokens for the grant tests, the store's included. Keys are made at run time. */
object GrantFixtures {
    val NOW: Instant = Instant.parse("2026-12-17T12:00:00Z")
    val NOW_SECONDS = NOW.epochSecond

    const val SUB = "dev:owner@example.com"
    const val UPLOAD_ID = "40000000-0000-4000-8000-000000000001"
    const val FOLDER_ID = "10000000-0000-4000-8000-000000000001"
    const val ASSET_ID = "30000000-0000-4000-8000-000000000001"
    const val BLOB_ID = "0123456789abcdef0123456789abcdef"
    const val JTI = "0123456789abcdef0123"
    const val OTHER_UPLOAD_ID = "40000000-0000-4000-8000-000000000002"
    const val OTHER_BLOB_ID = "fedcba9876543210fedcba9876543210"

    val pair = GrantKeys.generate()
    val otherPair = GrantKeys.generate()
    val publicPem: String = GrantKeys.publicKeyPem(pair.public)
    val privatePem: String = GrantKeys.privateKeyPem(pair.private)

    private val json = JsonMapper.builder().build()
    private val base64 = Base64.getUrlEncoder().withoutPadding()

    fun envelope(action: GrantAction, iat: Long = NOW_SECONDS, exp: Long = iat + action.ttlSeconds) =
        GrantEnvelope(Grants.ISSUER, Grants.AUDIENCE, SUB, JTI, iat, exp)

    fun claims(action: GrantAction, iat: Long = NOW_SECONDS, exp: Long = iat + action.ttlSeconds): GrantClaims {
        val envelope = envelope(action, iat, exp)
        return when (action) {
            GrantAction.UPLOAD -> UploadGrant(envelope, UPLOAD_ID, FOLDER_ID, 1234, "video/quicktime")
            GrantAction.COMPLETE -> CompleteGrant(envelope, UPLOAD_ID)
            GrantAction.VIEW -> ViewGrant(envelope, ASSET_ID, BLOB_ID, "Beach.mov")
            GrantAction.DELETE -> DeleteGrant(envelope, BLOB_ID)
        }
    }

    fun token(action: GrantAction, iat: Long = NOW_SECONDS, exp: Long = iat + action.ttlSeconds, key: PrivateKey = pair.private) =
        GrantJws.sign(claims(action, iat, exp), key)

    /** The claims of a grant the api would sign, as JSON fields; null in overrides removes a field. */
    fun fields(action: GrantAction, overrides: Map<String, Any?> = emptyMap()): Map<String, Any?> {
        val own = when (action) {
            GrantAction.UPLOAD -> mapOf("uploadId" to UPLOAD_ID, "folderId" to FOLDER_ID, "size" to 1234, "mime" to "video/quicktime")
            GrantAction.COMPLETE -> mapOf("uploadId" to UPLOAD_ID)
            GrantAction.VIEW -> mapOf("assetId" to ASSET_ID, "blobId" to BLOB_ID, "filename" to "Beach.mov")
            GrantAction.DELETE -> mapOf("blobId" to BLOB_ID)
        }
        val registered = mapOf(
            "iss" to Grants.ISSUER,
            "aud" to Grants.AUDIENCE,
            "sub" to SUB,
            "jti" to JTI,
            "iat" to NOW_SECONDS,
            "exp" to NOW_SECONDS + action.ttlSeconds,
            "act" to action.wire,
        )
        return (registered + own + overrides).filterValues { it != null }
    }

    /** A token signed by hand with Ed25519, for what the issuer would never make. */
    fun signed(payload: Any, header: Any = mapOf("alg" to "EdDSA"), key: PrivateKey = pair.private): String {
        val input = encode(header) + "." + encode(payload)
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key)
        signer.update(input.toByteArray())
        return input + "." + base64.encodeToString(signer.sign())
    }

    fun encode(value: Any): String = base64.encodeToString(if (value is String) value.toByteArray() else json.writeValueAsBytes(value))

    fun decodePayload(token: String): Map<*, *> =
        json.readValue(Base64.getUrlDecoder().decode(token.split('.')[1]), Map::class.java)
}
