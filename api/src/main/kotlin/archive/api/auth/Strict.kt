package archive.api.auth

import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.Base64

/** JSON as sign-in reads it: duplicate keys and anything after the value are refused. */
internal val strictJson: JsonMapper = JsonMapper.builder()
    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

private val BASE64URL = Regex("^[A-Za-z0-9_-]+$")
private val base64url = Base64.getUrlEncoder().withoutPadding()

/** The bytes of unpadded base64url in its one canonical spelling; null for anything else. */
internal fun canonicalBase64url(text: String): ByteArray? {
    val bytes = if (BASE64URL.matches(text)) runCatching { Base64.getUrlDecoder().decode(text) }.getOrNull() else null
    return bytes?.takeIf { base64url.encodeToString(it) == text }
}

/** The member's text, or null when it is missing or not a string. */
internal fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()

/** Compared in constant time. */
internal fun sameText(sent: String?, expected: String): Boolean =
    sent != null && MessageDigest.isEqual(sent.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
