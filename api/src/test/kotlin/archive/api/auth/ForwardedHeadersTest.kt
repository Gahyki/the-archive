package archive.api.auth

import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment
import kotlin.test.Test
import kotlin.test.assertEquals

class ForwardedHeadersTest {
    private fun trusted(vararg properties: Pair<String, String>): Boolean =
        ForwardedHeaders.trusted(MockEnvironment().apply { properties.forEach { (name, value) -> setProperty(name, value) } })

    private fun trustedFromEnv(vararg variables: Pair<String, String>): Boolean {
        val environment = MockEnvironment()
        environment.propertySources.addFirst(
            SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, mapOf<String, Any>(*variables)),
        )
        return ForwardedHeaders.trusted(environment)
    }

    @Test
    fun `addresses come from the socket unless a strategy or a cloud platform says otherwise`() {
        assertEquals(false, trusted())
        assertEquals(false, trusted("server.request.header.forwarded.strategy" to "none"))
        assertEquals(false, trusted("server.forward-headers-strategy" to "NONE"))
        assertEquals(false, trusted("spring.main.cloud-platform" to "none"))
        for ((name, value) in listOf(
            "server.request.header.forwarded.strategy" to "web-server",
            "server.request.header.forwarded.strategy" to "framework",
            "server.forward-headers-strategy" to "native",
            "server.forward-headers-strategy" to "FRAMEWORK",
            "spring.main.cloud-platform" to "kubernetes",
        )) {
            assertEquals(true, trusted(name to value), "$name=$value")
        }
        assertEquals(true, trusted("server.forward-headers-strategy" to "none", "server.request.header.forwarded.strategy" to "framework"))
    }

    @Test
    fun `Tomcat's remote-IP header settings turn its RemoteIpValve on, whatever the strategy says`() {
        for (name in listOf("server.tomcat.remoteip.remote-ip-header", "server.tomcat.remoteip.protocol-header")) {
            assertEquals(true, trusted(name to "x-forwarded-for"), name)
            for (strategy in listOf("server.forward-headers-strategy", "server.request.header.forwarded.strategy")) {
                assertEquals(true, trusted(name to "x-forwarded-for", strategy to "none"), "$name, $strategy none")
            }
            assertEquals(false, trusted(name to "  "), "$name blank")
        }
        assertEquals(true, trustedFromEnv("SERVER_TOMCAT_REMOTEIP_REMOTEIPHEADER" to "x-forwarded-for"))
        assertEquals(true, trustedFromEnv("SERVER_TOMCAT_REMOTEIP_PROTOCOLHEADER" to "x-forwarded-proto"))
        assertEquals(false, trustedFromEnv("SERVER_TOMCAT_REMOTEIP_REMOTEIPHEADER" to ""))
        val hostAndPort = arrayOf(
            "server.tomcat.remoteip.host-header" to "x-forwarded-host",
            "server.tomcat.remoteip.port-header" to "x-forwarded-port",
        )
        assertEquals(false, trusted(*hostAndPort), "host and port headers alone add no valve")
    }
}
