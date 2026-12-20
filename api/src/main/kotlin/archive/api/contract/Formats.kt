package archive.api.contract

import com.fasterxml.jackson.annotation.JsonValue

enum class AssetKind(@get:JsonValue val wire: String) {
    IMAGE("image"),
    VIDEO("video"),
    AUDIO("audio"),
    PDF("pdf"),
}

/** Every type Archive takes (AcceptedMime in the specs). The store decides the real type by sniffing the bytes. */
enum class AcceptedMime(@get:JsonValue val wire: String, val kind: AssetKind) {
    PDF("application/pdf", AssetKind.PDF),
    JPEG("image/jpeg", AssetKind.IMAGE),
    PNG("image/png", AssetKind.IMAGE),
    HEIC("image/heic", AssetKind.IMAGE),
    HEIF("image/heif", AssetKind.IMAGE),
    WEBP("image/webp", AssetKind.IMAGE),
    MP4("video/mp4", AssetKind.VIDEO),
    QUICKTIME("video/quicktime", AssetKind.VIDEO),
    MP3("audio/mpeg", AssetKind.AUDIO),
    M4A("audio/mp4", AssetKind.AUDIO),
    AAC("audio/aac", AssetKind.AUDIO),
    ;

    companion object {
        /** MP4, MOV and M4A are one container whose tracks decide video or audio; ADTS AAC is often declared as M4A. */
        private val MP4_FAMILY_DECLARED = setOf(MP4, QUICKTIME, M4A, AAC)
        private val MP4_FAMILY_SNIFFED = setOf(MP4, QUICKTIME, M4A)

        fun fromWire(value: String): AcceptedMime? = entries.firstOrNull { it.wire == value }

        /** Whether the type the bytes turned out to be fits the declared one: the same kind, or in the MP4 family either kind. */
        fun sniffedFitsDeclared(declared: AcceptedMime, sniffed: AcceptedMime): Boolean =
            declared.kind == sniffed.kind || (declared in MP4_FAMILY_DECLARED && sniffed in MP4_FAMILY_SNIFFED)
    }
}

/** DerivativeState in the specs: whether the store has, or is making, a copy every browser plays. */
enum class DerivativeState(@get:JsonValue val wire: String) {
    NOT_NEEDED("not-needed"),
    PENDING("pending"),
    READY("ready"),
    FAILED("failed"),
    NO_TRANSCODER("no-transcoder"),
    ;

    companion object {
        fun fromWire(value: String): DerivativeState? = entries.firstOrNull { it.wire == value }
    }
}
