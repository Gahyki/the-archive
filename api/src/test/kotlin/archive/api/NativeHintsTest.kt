package archive.api

import archive.api.config.DbHints
import archive.api.config.JsonShapeHints
import archive.api.contract.ApiError
import archive.api.contract.ApiErrorDetail
import archive.api.contract.CreateUploadRequest
import archive.api.contract.ErrorCode
import archive.api.storeclient.StoreBlobInfo
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.TypeReference
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates
import org.springframework.context.annotation.ImportRuntimeHints
import kotlin.test.Test
import kotlin.test.assertTrue

/** The native image can read and write the shapes the api handles by hand (a JVM test can't fail on missing hints). */
class NativeHintsTest {
    @Test
    fun `every hand-written JSON shape is reflectable in the native image`() {
        val hints = RuntimeHints().also { JsonShapeHints().registerHints(it, javaClass.classLoader) }
        for (type in listOf(ApiError::class, ApiErrorDetail::class, ErrorCode::class, CreateUploadRequest::class, StoreBlobInfo::class)) {
            assertTrue(RuntimeHintsPredicates.reflection().onType(type.java).test(hints), "${type.simpleName} has no reflection hints")
        }
        for (type in listOf(emptyList<String>(), emptySet<String>(), emptyMap<String, String>(), buildList { add(1) }).map { it.javaClass }) {
            assertTrue(RuntimeHintsPredicates.reflection().onType(type).test(hints), "${type.name} has no reflection hints")
        }
        assertTrue(JsonShapeHints.shapes(javaClass.classLoader).size >= 20, "the scan found too few classes")
    }

    @Test
    fun `pgjdbc can make the TLS socket factory DatabaseUrl names, in the native image`() {
        val hints = RuntimeHints().also { DbHints().registerHints(it, javaClass.classLoader) }
        val factory = RuntimeHintsPredicates.reflection().onType(TypeReference.of(DbHints.SSL_FACTORY))
        assertTrue(factory.withMemberCategory(MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS).test(hints), "no hint for ${DbHints.SSL_FACTORY}")
        assertTrue(DbHints::class in ArchiveApi::class.java.getAnnotation(ImportRuntimeHints::class.java).value, "ArchiveApi doesn't import DbHints")
    }
}
