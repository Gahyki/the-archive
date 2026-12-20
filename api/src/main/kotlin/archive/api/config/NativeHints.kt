package archive.api.config

import org.springframework.aot.hint.BindingReflectionHintsRegistrar
import org.springframework.aot.hint.MemberCategory
import org.springframework.aot.hint.RuntimeHints
import org.springframework.aot.hint.RuntimeHintsRegistrar
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.TypeFilter
import org.springframework.util.ClassUtils

/**
 * For the native image: Jackson's Kotlin module reads each JSON shape's
 * Kotlin metadata by reflection. Spring's AOT covers controllers' own bodies;
 * the api also reads and writes JSON by hand (errors from filters, the
 * store's answers, upload requests), so every class in these packages gets
 * the same hints, found when the image is built. So do Kotlin's own
 * collections that can be a field's value (emptyList() and the like).
 */
class JsonShapeHints : RuntimeHintsRegistrar {
    override fun registerHints(hints: RuntimeHints, classLoader: ClassLoader?) {
        val kotlin = KOTLIN_COLLECTIONS.map { ClassUtils.resolveClassName(it, classLoader) }
        BindingReflectionHintsRegistrar().registerReflectionHints(hints.reflection(), *(shapes(classLoader) + kotlin).toTypedArray())
    }

    companion object {
        val PACKAGES = listOf("archive.api.contract", "archive.api.storeclient")

        val KOTLIN_COLLECTIONS = listOf(
            "kotlin.collections.EmptyList",
            "kotlin.collections.EmptySet",
            "kotlin.collections.EmptyMap",
            "kotlin.collections.builders.ListBuilder",
            "kotlin.collections.builders.SetBuilder",
            "kotlin.collections.builders.MapBuilder",
        )

        fun shapes(classLoader: ClassLoader?): List<Class<*>> {
            val scanner = ClassPathScanningCandidateComponentProvider(false).apply { addIncludeFilter(TypeFilter { _, _ -> true }) }
            return PACKAGES.flatMap { scanner.findCandidateComponents(it) }
                .mapNotNull { it.beanClassName }
                .map { ClassUtils.resolveClassName(it, classLoader) }
        }
    }
}

/** For the native image: pgjdbc makes its TLS socket factory from the class name in sslfactory (DatabaseUrl). */
class DbHints : RuntimeHintsRegistrar {
    override fun registerHints(hints: RuntimeHints, classLoader: ClassLoader?) {
        hints.reflection().registerTypeIfPresent(classLoader, SSL_FACTORY, MemberCategory.INVOKE_PUBLIC_CONSTRUCTORS)
    }

    companion object {
        const val SSL_FACTORY = "org.postgresql.ssl.DefaultJavaSSLFactory"
    }
}
