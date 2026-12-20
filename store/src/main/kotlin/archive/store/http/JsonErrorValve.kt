package archive.store.http

import archive.store.contract.ErrorCode
import org.apache.catalina.Lifecycle
import org.apache.catalina.connector.Request
import org.apache.catalina.connector.Response
import org.apache.catalina.core.StandardHost
import org.apache.catalina.valves.ErrorReportValve
import org.apache.coyote.ActionCode
import org.apache.coyote.Adapter
import org.apache.coyote.Request as CoyoteRequest
import org.apache.coyote.Response as CoyoteResponse
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.core.Ordered
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Errors Tomcat answers itself, before the app sees the request (a URL it
 * won't normalize, a broken header), get the same generic JSON and headers as
 * every other answer instead of Tomcat's own page.
 */
class JsonErrorValve : ErrorReportValve() {
    override fun report(request: Request, response: Response, throwable: Throwable?) {
        if (response.status < 400 || response.contentWritten > 0 || !response.setErrorReported()) {
            return
        }
        val ioAllowed = AtomicBoolean(false)
        response.coyoteResponse.action(ActionCode.IS_IO_ALLOWED, ioAllowed)
        if (!ioAllowed.get()) {
            return
        }
        // Tomcat's 501 (CONNECT, an unknown Transfer-Encoding), 505 (an unknown HTTP version) and 417 (an Expect it
        // doesn't know) are the caller's, and plain 400s in the specs.
        if (response.status == 501 || response.status == 505 || response.status == 417) {
            response.status = 400
        }
        val status = response.status
        val (code, message) = when {
            status == 404 || status == 405 -> ErrorCode.NO_ROUTE to "Not found."
            status == 413 -> ErrorCode.PAYLOAD_TOO_LARGE to "That is too large."
            status in 400..499 -> ErrorCode.INVALID_REQUEST to "Check what you sent."
            else -> ErrorCode.INTERNAL to "Something went wrong."
        }
        response.contentType = "application/json"
        response.characterEncoding = "UTF-8"
        AnswerHeaders.ALL.forEach(response::setHeader)
        response.reporter?.let { writer ->
            writer.write("""{"error":{"code":"${code.wire}","message":"$message"}}""")
            response.finishResponse()
        }
    }
}

/**
 * Tomcat answers OPTIONS * itself, before any valve: a 200 with Allow, or, when it refused the request line or a
 * header, that refusal's status (501 and 505 among them) with none of the answer headers. A refused one goes on as
 * a refused request for a path does, so JsonErrorValve answers it.
 */
class RefusedOptionsStar(private val tomcat: Adapter) : Adapter by tomcat {
    override fun service(req: CoyoteRequest, res: CoyoteResponse) {
        if (res.isError && req.requestURI().equals("*")) {
            req.requestURI().setBytes(byteArrayOf('/'.code.toByte()), 0, 1)
        }
        tomcat.service(req, res)
    }
}

/** Swaps Tomcat's error page valve (Spring Boot's, without server details) for JsonErrorValve, and adds RefusedOptionsStar. */
class JsonErrorPages : WebServerFactoryCustomizer<TomcatServletWebServerFactory>, Ordered {
    override fun customize(factory: TomcatServletWebServerFactory) {
        factory.addConnectorCustomizers({ connector ->
            connector.addLifecycleListener { event ->
                if (event.type == Lifecycle.AFTER_INIT_EVENT) {
                    connector.protocolHandler.adapter = RefusedOptionsStar(connector.protocolHandler.adapter)
                }
            }
        })
        factory.addContextCustomizers({ context ->
            val host = context.parent as StandardHost
            host.errorReportValveClass = JsonErrorValve::class.java.name
            val pipeline = host.pipeline
            pipeline.valves.filter { it is ErrorReportValve && it !is JsonErrorValve }.forEach(pipeline::removeValve)
            pipeline.addValve(JsonErrorValve())
        })
    }

    override fun getOrder() = Ordered.LOWEST_PRECEDENCE
}
