package archive.api.http

import archive.api.contract.Account
import archive.api.contract.ErrorCode
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.http.MediaType
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.cfg.CoercionAction
import tools.jackson.databind.cfg.CoercionInputShape
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.type.LogicalType
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule

/** Controllers take the signed-in account as a parameter: fun list(account: Account). */
class AccountArgument : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == Account::class.java

    override fun resolveArgument(
        parameter: MethodParameter,
        mavContainer: ModelAndViewContainer?,
        webRequest: NativeWebRequest,
        binderFactory: WebDataBinderFactory?,
    ): Account = (SecurityContextHolder.getContext().authentication as? AccountAuthentication)?.account
        ?: throw ApiException(401, ErrorCode.UNAUTHENTICATED, "Sign in to use Archive.")
}

@Configuration(proxyBeanMethods = false)
class WebConfig : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(AccountArgument())
    }

    /** Answers are application/json whatever Accept says: Spring would copy Accept's type, parameters and all, into Content-Type. */
    override fun configureContentNegotiation(configurer: ContentNegotiationConfigurer) {
        configurer.ignoreAcceptHeader(true).defaultContentType(MediaType.APPLICATION_JSON)
    }

    /**
     * Request bodies are read strictly, the way the spec reads them: unknown
     * fields, duplicate keys, trailing data, nulls for numbers, and numbers
     * sent as text (or text as numbers) are all refused.
     */
    @Bean
    fun strictJson() = JsonMapperBuilderCustomizer { builder ->
        builder.addModule(KotlinModule.Builder().enable(KotlinFeature.StrictNullChecks).build())
        builder.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        builder.enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        builder.enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        builder.disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
        builder.enable(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
        builder.enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        builder.withCoercionConfig(LogicalType.Integer) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
        builder.withCoercionConfig(LogicalType.Float) { it.setCoercion(CoercionInputShape.String, CoercionAction.Fail) }
        builder.withCoercionConfig(LogicalType.Boolean) {
            it.setCoercion(CoercionInputShape.String, CoercionAction.Fail)
            it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
        }
        builder.withCoercionConfig(LogicalType.Textual) {
            it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
            it.setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
            it.setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
        }
        builder.withCoercionConfig(LogicalType.Enum) { it.setCoercion(CoercionInputShape.Integer, CoercionAction.Fail) }
    }
}
