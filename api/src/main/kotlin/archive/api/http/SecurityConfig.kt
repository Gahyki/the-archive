package archive.api.http

import archive.api.access.AccessPolicy
import archive.api.auth.AccountResolver
import archive.api.auth.SignInRoutes
import archive.api.config.ApiConfig
import archive.api.contract.ErrorCode
import jakarta.servlet.DispatcherType
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.HttpMethod
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
import org.springframework.security.web.savedrequest.NullRequestCache
import org.springframework.security.web.session.DisableEncodeUrlFilter
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher
import tools.jackson.databind.json.JsonMapper

/**
 * The api's one filter chain, in order: every header read (a refused one is a
 * 400), no-store, the 64 KiB body limit, the Origin check (POST, PUT, PATCH,
 * DELETE), then who is calling (AccountResolver), then the rules: /api/health
 * and the sign-in routes are public; every other /api route needs an account
 * AccessPolicy admits (401 without one, 403 for members). File bytes never
 * pass the api.
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {
    @Bean
    fun errorWriter(json: JsonMapper) = ErrorWriter(json)

    @Bean
    fun pathParamCheck(errors: ErrorWriter) = FilterRegistrationBean(PathParamCheck(errors)).apply { order = Ordered.HIGHEST_PRECEDENCE }

    @Bean
    fun apiFilterChain(
        http: HttpSecurity,
        config: ApiConfig,
        resolver: AccountResolver,
        access: AccessPolicy,
        errors: ErrorWriter,
    ): SecurityFilterChain {
        val admitted = AuthorizationManager<RequestAuthorizationContext> { authentication, _ ->
            val account = (authentication.get() as? AccountAuthentication)?.account
            AuthorizationDecision(account != null && access.admits(account))
        }
        http {
            csrf { disable() }
            cors { disable() }
            httpBasic { disable() }
            formLogin { disable() }
            logout { disable() }
            requestCache { requestCache = NullRequestCache() }
            sessionManagement { sessionCreationPolicy = SessionCreationPolicy.STATELESS }
            headers {
                cacheControl { disable() }
                frameOptions { deny = true }
                referrerPolicy { policy = ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER }
                contentSecurityPolicy { policyDirectives = AnswerHeaders.CSP }
                crossOriginResourcePolicy { policy = CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy.SAME_ORIGIN }
            }
            authorizeHttpRequests {
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ERROR), permitAll)
                authorize(HttpMethod.GET, "/api/health", permitAll)
                for (path in SignInRoutes.PUBLIC_PATHS) {
                    authorize(path, permitAll)
                }
                authorize("/api/**", admitted)
                authorize(anyRequest, permitAll)
            }
            exceptionHandling {
                authenticationEntryPoint = { _, response, _ ->
                    errors.write(response, 401, ErrorCode.UNAUTHENTICATED, "Sign in to use Archive.")
                }
                accessDeniedHandler = { _, response, _ ->
                    errors.write(response, 403, ErrorCode.FORBIDDEN, "Archive is for owner and premium accounts.")
                }
            }
            addFilterBefore<DisableEncodeUrlFilter>(HeaderCheck(errors))
            addFilterBefore<AnonymousAuthenticationFilter>(NoStore())
            addFilterBefore<AnonymousAuthenticationFilter>(BodyLimit(errors))
            addFilterBefore<AnonymousAuthenticationFilter>(OriginCheck(config.webOrigins, errors))
            addFilterBefore<AnonymousAuthenticationFilter>(AccountFilter(resolver))
        }
        return http.build()
    }
}

/** The headers every answer has: Spring Security's (and NoStore's) here, and Tomcat's own refusals' (JsonErrorValve). */
object AnswerHeaders {
    const val CSP = "default-src 'none'; frame-ancestors 'none'"

    val ALL = mapOf(
        "Cache-Control" to "no-store",
        "X-Content-Type-Options" to "nosniff",
        "X-Frame-Options" to "DENY",
        "Content-Security-Policy" to CSP,
        "Referrer-Policy" to "no-referrer",
        "Cross-Origin-Resource-Policy" to "same-origin",
    )
}
