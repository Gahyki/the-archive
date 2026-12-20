package archive.store

import archive.openapi.OpenApiSpec
import archive.openapi.SpecCoverage
import archive.store.testing.StoreHttpTest
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
import kotlin.test.Test
import kotlin.test.assertEquals

/** Every route the store serves is in openapi/store.yaml, and every operation there is served. */
class SpecCoverageTest : StoreHttpTest() {
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    lateinit var mappings: RequestMappingHandlerMapping

    @Test
    fun `served routes and the spec line up`() {
        val served = mappings.handlerMethods.keys.flatMap { info ->
            val methods = info.methodsCondition.methods.map { it.name }
            info.patternValues.filter { it != "/error" }.flatMap { pattern -> methods.map { "$it $pattern" } }
        }.toSet()
        assertEquals(emptyList(), SpecCoverage.problems(OpenApiSpec.store, served))
    }
}
