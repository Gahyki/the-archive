package archive.store.http

import archive.store.config.StoreConfig
import archive.store.contract.ErrorCode
import archive.store.contract.StoreHeaders
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.http.HttpMethod
import org.springframework.http.server.ServerHttpRequest
import org.springframework.http.server.ServerHttpResponse
import org.springframework.http.server.ServletServerHttpResponse
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.invoke
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter
import org.springframework.security.web.savedrequest.NullRequestCache
import org.springframework.security.web.util.matcher.DispatcherTypeRequestMatcher
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.CorsUtils
import org.springframework.web.cors.DefaultCorsProcessor
import org.springframework.web.cors.UrlBasedCorsConfigurationSource
import org.springframework.web.filter.CorsFilter
import org.springframework.web.filter.OncePerRequestFilter
import tools.jackson.databind.json.JsonMapper

/**
 * The store's one filter chain. Only the routes in openapi/store.yaml get
 * through; anything else answers 404 as if nothing were there. Every route
 * but /health checks its own grant (archive.store.grants). No cookies or
 * sessions: grants ride in the Authorization header (or ?grant= on renditions).
 */
@Configuration(proxyBeanMethods = false)
class SecurityConfig {
    @Bean
    fun errorWriter(json: JsonMapper) = ErrorWriter(json)

    @Bean
    fun pathParamCheck(errors: ErrorWriter) = FilterRegistrationBean(PathParamCheck(errors)).apply { order = Ordered.HIGHEST_PRECEDENCE }

    @Bean
    fun storeFilterChain(http: HttpSecurity, config: StoreConfig, errors: ErrorWriter): SecurityFilterChain {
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
                contentSecurityPolicy { policyDirectives = StoreHeaders.CSP }
                crossOriginResourcePolicy { policy = CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy.CROSS_ORIGIN }
            }
            authorizeHttpRequests {
                authorize(DispatcherTypeRequestMatcher(DispatcherType.ERROR), permitAll)
                authorize(HttpMethod.GET, "/health", permitAll)
                authorize(HttpMethod.HEAD, "/uploads/*", permitAll)
                authorize(HttpMethod.PATCH, "/uploads/*", permitAll)
                authorize(HttpMethod.DELETE, "/uploads/*", permitAll)
                authorize(HttpMethod.POST, "/uploads/*/complete", permitAll)
                authorize(HttpMethod.GET, "/blobs/*", permitAll)
                authorize(HttpMethod.DELETE, "/blobs/*", permitAll)
                authorize(HttpMethod.GET, "/blobs/*/*", permitAll)
                authorize(anyRequest, denyAll)
            }
            exceptionHandling {
                authenticationEntryPoint = { request, response, _ -> errors.noRoute(request, response) }
                accessDeniedHandler = { request, response, _ -> errors.noRoute(request, response) }
            }
            addFilterAt<CorsFilter>(CorsFilter(corsFor(config.webOrigins)).apply { setCorsProcessor(WebAppCors(errors)) })
            addFilterBefore<CorsFilter>(NoStore())
        }
        return http.build()
    }

    /** The web app's origins only, never with credentials. */
    private fun corsFor(origins: List<String>) = UrlBasedCorsConfigurationSource().apply {
        registerCorsConfiguration(
            "/**",
            CorsConfiguration().apply {
                allowedOrigins = origins
                allowedMethods = listOf("GET", "HEAD", "PATCH", "DELETE")
                allowedHeaders = listOf("Authorization", "Content-Type", "Range", StoreHeaders.UPLOAD_OFFSET)
                exposedHeaders = listOf(
                    StoreHeaders.UPLOAD_OFFSET,
                    StoreHeaders.UPLOAD_LENGTH,
                    "Content-Length",
                    "Content-Range",
                    "Accept-Ranges",
                )
                allowCredentials = false
                maxAge = 600
            },
        )
    }
}

/**
 * Like Spring's, but a request from any other origin goes on without CORS
 * headers (the browser keeps the answer from that page), and a refused
 * preflight, or an Origin Spring can't read, is an ApiError.
 */
class WebAppCors(private val errors: ErrorWriter) : DefaultCorsProcessor() {
    /** Spring refuses an Origin that isn't a URL, but not one for this host whose port isn't an int (past 2147483647, or {x}): a 500. */
    override fun processRequest(config: CorsConfiguration?, request: HttpServletRequest, response: HttpServletResponse): Boolean {
        val readable = try {
            CorsUtils.isCorsRequest(request)
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        }
        if (!readable) {
            rejectRequest(ServletServerHttpResponse(response))
            return false
        }
        return super.processRequest(config, request, response)
    }

    override fun handleInternal(
        request: ServerHttpRequest,
        response: ServerHttpResponse,
        config: CorsConfiguration,
        preFlightRequest: Boolean,
    ): Boolean {
        if (!preFlightRequest && checkOrigin(config, request.headers.origin) == null) {
            return true
        }
        return super.handleInternal(request, response, config, preFlightRequest)
    }

    /** Each allowed name once, as the config spells it: Spring's repeats each one asked, so the answer outgrows the request. */
    override fun checkHeaders(config: CorsConfiguration, requestHeaders: List<String>): List<String>? =
        super.checkHeaders(config, requestHeaders)?.let { asked ->
            config.allowedHeaders.orEmpty().filter { name -> asked.any { it.equals(name, ignoreCase = true) } }
        }

    override fun rejectRequest(response: ServerHttpResponse) {
        val servlet = (response as ServletServerHttpResponse).servletResponse
        errors.write(servlet, 403, ErrorCode.ORIGIN_REFUSED, "This origin may not call the store.")
    }
}

/** The headers every answer has: Spring Security's (and NoStore's) here, and Tomcat's own refusals' (JsonErrorValve). */
object AnswerHeaders {
    val ALL = mapOf(
        "Cache-Control" to "no-store",
        "X-Content-Type-Options" to "nosniff",
        "X-Frame-Options" to "DENY",
        "Content-Security-Policy" to StoreHeaders.CSP,
        "Referrer-Policy" to "no-referrer",
        "Cross-Origin-Resource-Policy" to "cross-origin",
    )
}

/** Cache-Control: no-store on every answer, user files included. */
class NoStore : OncePerRequestFilter() {
    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        response.setHeader("Cache-Control", "no-store")
        chain.doFilter(request, response)
    }
}
