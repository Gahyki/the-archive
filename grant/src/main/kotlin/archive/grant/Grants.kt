package archive.grant

/**
 * The grant format the api signs and the store checks: a JWS (compact
 * serialization) signed with Ed25519, JWS alg "EdDSA", on the JDK's own
 * Ed25519 (no JWT library). The api holds the PKCS#8 private key, the store
 * only the X.509 (SPKI) public key; both PEM in env, literal "\n" allowed.
 * One grant allows one action on one id until exp.
 */
object Grants {
    const val ISSUER = "archive-api"
    const val AUDIENCE = "archive-store"
    const val ALGORITHM = "EdDSA"

    const val PRIVATE_KEY_ENV = "ARCHIVE_GRANT_PRIVATE_KEY"
    const val PUBLIC_KEY_ENV = "ARCHIVE_GRANT_PUBLIC_KEY"

    /** How far the store's clock may differ from the api's when checking iat and exp. */
    const val CLOCK_TOLERANCE_SECONDS = 60L

    /** A key variable's PEM with literal "\n" turned into newlines; null when it is unset or blank. */
    fun pemFromEnv(value: String?): String? = value?.replace("\\n", "\n")?.trim()?.ifEmpty { null }
}

/**
 * upload: browser to store, send the bytes of one pending upload.
 * complete: api to store, finish that upload and get its BlobInfo.
 * view: browser (or api) to store, read one blob's info and renditions.
 * delete: api to store, delete one blob.
 */
enum class GrantAction(val wire: String, val ttlSeconds: Long) {
    UPLOAD("upload", 60 * 60),
    COMPLETE("complete", 2 * 60),
    VIEW("view", 30 * 60),
    DELETE("delete", 2 * 60),
    ;

    companion object {
        fun fromWire(value: String): GrantAction? = entries.firstOrNull { it.wire == value }
    }
}

/** The shapes of the values grants carry. Messages name the claim, never its value. */
object GrantValues {
    private val UUID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val BLOB_ID = Regex("^[0-9a-f]{32}$")
    private val JTI = Regex("^[A-Za-z0-9_-]{16,64}$")
    private val CONTROL = Regex("\\p{Cc}")

    const val MAX_TEXT_LENGTH = 255

    /** 9999-12-31T23:59:59Z: no grant carries a later time. */
    const val MAX_EPOCH_SECONDS = 253_402_300_799L

    /** A canonical UUID in lower case, as the api writes ids. */
    fun requireUuid(value: String, claim: String) = require(UUID.matches(value)) { "$claim must be a lower-case UUID" }

    /** The store's blob ids: 32 lower-case hex characters (128 random bits, never from a name or a path). */
    fun isBlobId(value: String): Boolean = BLOB_ID.matches(value)

    fun requireBlobId(value: String, claim: String) = require(isBlobId(value)) { "$claim must be 32 lower-case hex characters" }

    /** 1 to 255 characters without control characters: iss, aud, sub, mime and filename. */
    fun isText(value: String): Boolean = value.length in 1..MAX_TEXT_LENGTH && !CONTROL.containsMatchIn(value)

    fun requireText(value: String, claim: String) =
        require(isText(value)) { "$claim must be 1 to $MAX_TEXT_LENGTH characters without control characters" }

    fun requireJti(value: String) = require(JTI.matches(value)) { "jti must be 16 to 64 base64url characters" }

    fun requireEpoch(value: Long, claim: String) = require(value in 0..MAX_EPOCH_SECONDS) { "$claim must be a time in epoch seconds" }
}

/** The registered claims every grant carries: iss, aud, sub (the account), jti (random), iat and exp (epoch seconds). */
data class GrantEnvelope(
    val iss: String,
    val aud: String,
    val sub: String,
    val jti: String,
    val iat: Long,
    val exp: Long,
) {
    init {
        GrantValues.requireText(iss, "iss")
        GrantValues.requireText(aud, "aud")
        GrantValues.requireText(sub, "sub")
        GrantValues.requireJti(jti)
        GrantValues.requireEpoch(iat, "iat")
        GrantValues.requireEpoch(exp, "exp")
    }
}

/**
 * One grant's own claims, by action. Building one checks every claim's shape,
 * so a grant of the wrong shape can be neither signed nor read. Ids are
 * checked against the request path by the store.
 */
sealed interface GrantClaims {
    val envelope: GrantEnvelope
    val action: GrantAction
}

/** size: the declared size, exactly what the store accepts. mime: the declared type; the sniffed type must be of its kind. */
data class UploadGrant(
    override val envelope: GrantEnvelope,
    val uploadId: String,
    val folderId: String,
    val size: Long,
    val mime: String,
) : GrantClaims {
    override val action get() = GrantAction.UPLOAD

    init {
        GrantValues.requireUuid(uploadId, "uploadId")
        GrantValues.requireUuid(folderId, "folderId")
        require(size > 0) { "size must be at least 1" }
        GrantValues.requireText(mime, "mime")
    }
}

data class CompleteGrant(override val envelope: GrantEnvelope, val uploadId: String) : GrantClaims {
    override val action get() = GrantAction.COMPLETE

    init {
        GrantValues.requireUuid(uploadId, "uploadId")
    }
}

/** filename: display name for Content-Disposition; the store encodes it and never uses it as a path. */
data class ViewGrant(
    override val envelope: GrantEnvelope,
    val assetId: String,
    val blobId: String,
    val filename: String,
) : GrantClaims {
    override val action get() = GrantAction.VIEW

    init {
        GrantValues.requireUuid(assetId, "assetId")
        GrantValues.requireBlobId(blobId, "blobId")
        GrantValues.requireText(filename, "filename")
    }
}

data class DeleteGrant(override val envelope: GrantEnvelope, val blobId: String) : GrantClaims {
    override val action get() = GrantAction.DELETE

    init {
        GrantValues.requireBlobId(blobId, "blobId")
    }
}
