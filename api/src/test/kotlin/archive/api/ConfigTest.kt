package archive.api

import archive.api.auth.AccountResolvers
import archive.api.auth.OidcResolver
import archive.api.auth.OidcSettings
import archive.api.auth.RefuseEveryone
import archive.api.config.ApiConfig
import archive.api.config.DatabaseUrl
import archive.api.config.EnvValues
import archive.api.contract.UploadLimits
import archive.api.testing.TestJson
import tools.jackson.databind.JsonNode
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ConfigTest {
    private fun config(vararg values: Pair<String, String>) = ApiConfig.from(mapOf(*values)::get)

    @Test
    fun `defaults bind loopback and point at the local store`() {
        val config = config()
        assertEquals("127.0.0.1", config.host)
        assertEquals(4301, config.port)
        assertNull(config.databaseUrl)
        assertEquals("http://127.0.0.1:4302", config.storeUrl)
        assertEquals(config.storeUrl, config.storeInternalUrl)
        assertEquals(listOf("http://127.0.0.1:4300", "http://localhost:4300"), config.webOrigins)
        assertEquals(UploadLimits.DEFAULT_MAX_FILE_BYTES, config.maxFileBytes)
    }

    @Test
    fun `a blank HOST still binds loopback`() {
        assertEquals("127.0.0.1", config("HOST" to "").host)
        assertEquals("127.0.0.1", config("HOST" to "  ").host)
        assertEquals("::1", config("HOST" to "::1").host)
    }

    @Test
    fun `ports and origins follow the env`() {
        val config = config("ARCHIVE_API_PORT" to "5001", "ARCHIVE_STORE_PORT" to "5002", "ARCHIVE_WEB_PORT" to "5000")
        assertEquals(5001, config.port)
        assertEquals("http://127.0.0.1:5002", config.storeUrl)
        assertEquals(listOf("http://127.0.0.1:5000", "http://localhost:5000"), config.webOrigins)
        assertEquals("https://store.example/base", config("ARCHIVE_STORE_URL" to "https://store.example/base/").storeUrl)
    }

    @Test
    fun `bad values stop start-up and the message names the variable`() {
        for ((name, value) in listOf(
            "ARCHIVE_API_PORT" to "70000",
            "ARCHIVE_API_PORT" to "http",
            "ARCHIVE_STORE_URL" to "ftp://store",
            "ARCHIVE_WEB_ORIGINS" to "http://127.0.0.1:4300/path",
            "ARCHIVE_MAX_FILE_BYTES" to "0",
            "HOST" to "nohost.invalid",
        )) {
            val error = assertFailsWith<IllegalArgumentException> { config(name to value) }
            assertTrue(name in error.message.orEmpty(), error.message)
            assertFalse(value in error.message.orEmpty(), error.message)
            assertNull(error.cause)
        }
    }

    @Test
    fun `loopback hosts are recognised and nothing else is`() {
        for (host in listOf("127.0.0.1", "127.1.2.3", "localhost", "::1", "[::1]", "::ffff:127.0.0.1")) {
            assertTrue(EnvValues.isLoopbackHost(host), host)
        }
        for (host in listOf(null, "", "0.0.0.0", "::", "192.0.2.10", "example.com", "127.0.0.1.example.com")) {
            assertFalse(EnvValues.isLoopbackHost(host), host.toString())
        }
    }

    @Test
    fun `origins must be bare http(s) origins`() {
        assertEquals(
            listOf("https://a.example", "http://127.0.0.1:4300"),
            EnvValues.origins("https://a.example, http://127.0.0.1:4300", "X", emptyList()),
        )
        assertEquals(listOf("http://d.example"), EnvValues.origins(null, "X", listOf("http://d.example")))
        for (bad in listOf("https://a.example/", "javascript:alert(1)", "not a url", "http://user@a.example")) {
            assertFailsWith<IllegalArgumentException>(bad) { EnvValues.origins(bad, "X", emptyList()) }
        }
    }

    @Test
    fun `database URLs become JDBC targets and never show their password`() {
        val url = DatabaseUrl.parse("postgres://archive:fake%40secret@127.0.0.1:5432/archive?sslmode=require")
        assertEquals("jdbc:postgresql://127.0.0.1:5432/archive?sslmode=require", url.jdbcUrl)
        assertEquals("archive", url.user)
        assertEquals("fake@secret", url.password)
        assertFalse("secret" in url.toString())
        val error = assertFailsWith<IllegalArgumentException> { DatabaseUrl.parse("mysql://u:fake-password@h/db") }
        assertFalse("fake-password" in error.message.orEmpty())
        assertFalse("fake-password" in config("DATABASE_URL" to "postgres://u:fake-password@h/db").toString())
    }

    @Test
    fun `loopback and jdbc URLs pass through as they are`() {
        assertEquals("jdbc:postgresql://localhost/app", DatabaseUrl.parse("postgres://u:fake-pw@localhost/app").jdbcUrl)
        assertEquals(
            "jdbc:postgresql://[::1]:5432/app?sslmode=disable&channel_binding=disable",
            DatabaseUrl.parse("postgresql://u:fake-pw@[::1]:5432/app?sslmode=disable&channel_binding=disable").jdbcUrl,
        )
        val jdbc = "jdbc:postgresql://db.example.com/app?sslmode=disable"
        assertEquals(DatabaseUrl(jdbc, null, null), DatabaseUrl.parse(jdbc))
    }

    @Test
    fun `a database off loopback is reached only with its certificate checked against the JDK's trust store`() {
        val neon = DatabaseUrl.parse(
            "postgresql://neondb_owner:fake-secret@ep-example-123456-pooler.us-east-1.aws.neon.example/neondb" +
                "?sslmode=require&channel_binding=require",
        )
        assertEquals(
            "jdbc:postgresql://ep-example-123456-pooler.us-east-1.aws.neon.example/neondb" +
                "?channelBinding=require&sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory",
            neon.jdbcUrl,
        )
        assertEquals("neondb_owner", neon.user)
        assertEquals("fake-secret", neon.password)
        assertEquals(
            "jdbc:postgresql://db.example.com:6543/app?options=x&sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory",
            DatabaseUrl.parse(
                "postgres://u:fake-pw@db.example.com:6543/app?sslmode=verify-ca&sslfactory=org.postgresql.ssl.NonValidatingFactory&options=x",
            ).jdbcUrl,
        )
    }

    @Test
    fun `a database off loopback with no sslmode, or a weaker one, stops start-up, and the message shows no part of the URL`() {
        val weak = listOf("?sslmode=disable", "?sslmode=allow", "?sslmode=prefer", "?sslmode=REQUIRE", "?sslmode=require&sslmode=disable")
        for (query in listOf("", "?channel_binding=require", "?sslmode=") + weak) {
            val error = assertFailsWith<IllegalArgumentException>(query) {
                DatabaseUrl.parse("postgres://u:fake-secret@db.example.com/app$query")
            }
            for (named in listOf("DATABASE_URL", "require", "verify-ca", "verify-full")) {
                assertTrue(named in error.message.orEmpty(), error.message)
            }
            for (part in listOf("fake-secret", "db.example.com", "/app")) {
                assertFalse(part in error.message.orEmpty(), error.message)
            }
        }
        val inQuery = assertFailsWith<IllegalArgumentException> { DatabaseUrl.parse("postgres://u@db.example.com/app?password=fake-secret&sslmode=prefer") }
        assertFalse("fake-secret" in inQuery.message.orEmpty(), inQuery.message)
    }

    @Test
    fun `the host, port and database come only from before the query, so a loopback URL can't reach another server`() {
        val params = listOf("host=db.example.com", "Host=db.example.com", "PGHOST=db.example.com", "port=6543", "dbname=other", "service=other")
        for (param in params) {
            val error = assertFailsWith<IllegalArgumentException>(param) {
                DatabaseUrl.parse("postgres://u:fake-secret@127.0.0.1:5432/app?$param")
            }
            assertFalse("db.example.com" in error.message.orEmpty() || "fake-secret" in error.message.orEmpty(), error.message)
        }
    }

    @Test
    fun `env values follow the shared cases`() {
        val cases = TestJson.mapper.readTree(javaClass.getResource("/openapi/cases/env.json")!!.readText())
        fun value(case: JsonNode) = case.path("value").takeUnless { it.isNull }?.asString()
        fun check(case: JsonNode, expected: (JsonNode) -> Any, read: () -> Any) {
            if (case.path("refused").asBoolean()) {
                assertFailsWith<IllegalArgumentException>(case.toString()) { read() }
            } else {
                assertEquals(expected(case.path("expected")), read(), case.toString())
            }
        }
        for (case in cases.path("bindHost")) {
            check(case, { it.asString() }) { EnvValues.bindHost(value(case)) }
        }
        for (case in cases.path("port")) {
            check(case, { it.asInt() }) { EnvValues.port(value(case), "X_PORT", case.path("fallback").asInt()) }
        }
        for (case in cases.path("long")) {
            check(case, { it.asLong() }) { EnvValues.long(value(case), "X_BYTES", case.path("fallback").asLong(), case.path("minimum").asLong()) }
        }
        for (case in cases.path("origins")) {
            check(case, { node -> node.toList().map { it.asString() } }) { EnvValues.origins(value(case), "X_ORIGINS", case.path("fallback").toList().map { it.asString() }) }
        }
    }

    private val webOrigins = listOf("https://archive.gahyki.com")
    private val sessionBytes = ByteArray(32) { (it * 7 + 1).toByte() }
    private val clientSecret = "fake-client-secret-" + "a".repeat(29)
    private val oidcEnv = mapOf(
        "ARCHIVE_OIDC_ISSUER" to "https://app.gahyki.com/api/oauth2",
        "ARCHIVE_OIDC_CLIENT_ID" to "archive",
        "ARCHIVE_OIDC_CLIENT_SECRET" to clientSecret,
        "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/api/auth/callback",
        "ARCHIVE_SESSION_SECRET" to Base64.getEncoder().encodeToString(sessionBytes),
    )

    private fun oidc(env: Map<String, String>, origins: List<String> = webOrigins) = OidcSettings.read(env::get, origins)

    private fun assertStops(env: Map<String, String>, named: List<String>, hidden: String?, origins: List<String> = webOrigins) {
        val error = assertFailsWith<IllegalArgumentException>(env.toString()) { oidc(env, origins) }
        for (name in named) {
            assertTrue(name in error.message.orEmpty(), error.message)
        }
        if (hidden != null) {
            assertFalse(hidden in error.message.orEmpty(), error.message)
        }
        assertNull(error.cause)
    }

    @Test
    fun `OIDC is off with the issuer unset or blank, and on with all five settings`() {
        assertNull(oidc(emptyMap()))
        assertNull(oidc(oidcEnv.mapValues { "" }))
        assertNull(oidc(oidcEnv.mapValues { "  " }))
        val settings = assertNotNull(oidc(oidcEnv))
        assertEquals("https://app.gahyki.com/api/oauth2", settings.issuer)
        assertEquals("archive", settings.clientId)
        assertEquals(clientSecret, settings.clientSecret)
        assertEquals("https://archive.gahyki.com/api/auth/callback", settings.redirectUrl)
        assertContentEquals(sessionBytes, settings.sessionSecret)
        assertTrue(settings.secureCookies)
        assertEquals("__Host-archive-signin", settings.stateCookie)
        assertEquals("__Host-archive-session", settings.sessionCookie)
        assertFalse(clientSecret in settings.toString() || oidcEnv.getValue("ARCHIVE_SESSION_SECRET") in settings.toString(), settings.toString())
    }

    @Test
    fun `over http on loopback or a localhost name the cookies lose Secure and the __Host- prefix`() {
        for (issuer in listOf("http://127.0.0.1:4720/api/oauth2", "http://app.localhost:4721/api/oauth2", "http://[::1]:4722/x", "http://localhost/")) {
            val settings = assertNotNull(
                oidc(
                    oidcEnv + mapOf("ARCHIVE_OIDC_ISSUER" to issuer, "ARCHIVE_OIDC_REDIRECT_URL" to "http://127.0.0.1:4723/api/auth/callback"),
                    listOf("http://127.0.0.1:4723"),
                ),
                issuer,
            )
            assertEquals(issuer, settings.issuer)
            assertFalse(settings.secureCookies)
            assertEquals("archive-signin", settings.stateCookie)
            assertEquals("archive-session", settings.sessionCookie)
        }
    }

    @Test
    fun `the session secret may be base64 or base64url, padded or not`() {
        val bytes = ByteArray(32) { 0xfb.toByte() }
        val standard = Base64.getEncoder().encodeToString(bytes)
        val url = Base64.getUrlEncoder().encodeToString(bytes)
        assertTrue('+' in standard && '-' in url && standard.endsWith("="))
        for (value in listOf(standard, standard.trimEnd('='), url, url.trimEnd('='))) {
            assertContentEquals(bytes, oidc(oidcEnv + ("ARCHIVE_SESSION_SECRET" to value))?.sessionSecret, value)
        }
    }

    @Test
    fun `a session secret that spells the client secret's bytes another way stops the api too`() {
        val short = "fake-client-secret-" + "a".repeat(24)
        assertEquals(43, short.length)
        val named = listOf("ARCHIVE_SESSION_SECRET", "ARCHIVE_OIDC_CLIENT_SECRET")
        assertStops(oidcEnv + mapOf("ARCHIVE_OIDC_CLIENT_SECRET" to short, "ARCHIVE_SESSION_SECRET" to "$short="), named, short)
        assertStops(oidcEnv + ("ARCHIVE_SESSION_SECRET" to clientSecret.replace('-', '+')), named, clientSecret)
    }

    @Test
    fun `a missing or bad OIDC setting stops the api, and the message names the variable, never its value`() {
        val bad = listOf(
            "ARCHIVE_OIDC_ISSUER" to "http://app.gahyki.com/api/oauth2",
            "ARCHIVE_OIDC_ISSUER" to "ftp://app.gahyki.com/api/oauth2",
            "ARCHIVE_OIDC_ISSUER" to "https://someone@app.example/api/oauth2",
            "ARCHIVE_OIDC_ISSUER" to "https://app.gahyki.com/api/oauth2?tenant=x",
            "ARCHIVE_OIDC_ISSUER" to "https://app.gahyki.com/api/oauth2#x",
            "ARCHIVE_OIDC_ISSUER" to "app.example/api/oauth2",
            "ARCHIVE_OIDC_ISSUER" to "https://app.gähyki.com/api/oauth2",
            "ARCHIVE_OIDC_ISSUER" to "http://127.0.0.1.example.com/api/oauth2",
            "ARCHIVE_OIDC_CLIENT_ID" to "Archive",
            "ARCHIVE_OIDC_CLIENT_ID" to "1archive",
            "ARCHIVE_OIDC_CLIENT_ID" to "arch_ive",
            "ARCHIVE_OIDC_CLIENT_ID" to "a".repeat(33),
            "ARCHIVE_OIDC_CLIENT_SECRET" to "b".repeat(42),
            "ARCHIVE_OIDC_CLIENT_SECRET" to "b".repeat(42) + "+",
            "ARCHIVE_OIDC_CLIENT_SECRET" to "b".repeat(43) + "=",
            "ARCHIVE_OIDC_CLIENT_SECRET" to "b".repeat(21) + ":" + "b".repeat(22),
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/api/auth/callback/",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/api/auth/Callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/api/auth/callback?x=1",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com/api/auth/callback#x",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://someone@archive.example/api/auth/callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "http://archive.gahyki.com/api/auth/callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://other.gahyki.com/api/auth/callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "https://archive.gahyki.com:443/api/auth/callback",
            "ARCHIVE_OIDC_REDIRECT_URL" to "archive.gahyki.com/api/auth/callback",
            "ARCHIVE_SESSION_SECRET" to Base64.getEncoder().encodeToString(ByteArray(31) { 1 }),
            "ARCHIVE_SESSION_SECRET" to "not base64 at all, not even close to it at all",
            "ARCHIVE_SESSION_SECRET" to "+-" + "c".repeat(44),
            "ARCHIVE_SESSION_SECRET" to clientSecret,
        )
        for ((name, value) in bad) {
            assertStops(oidcEnv + (name to value), listOf(name), value)
        }
        for (name in OidcSettings.WITH_ISSUER) {
            assertStops(oidcEnv - name, listOf(name, "ARCHIVE_OIDC_ISSUER"), null)
            assertStops(oidcEnv + (name to " "), listOf(name, "ARCHIVE_OIDC_ISSUER"), null)
        }
        assertStops(oidcEnv, listOf("ARCHIVE_OIDC_REDIRECT_URL", "ARCHIVE_WEB_ORIGINS"), oidcEnv.getValue("ARCHIVE_OIDC_REDIRECT_URL"), emptyList())
        assertStops(oidcEnv + ("ARCHIVE_SESSION_SECRET" to clientSecret), listOf("ARCHIVE_SESSION_SECRET", "ARCHIVE_OIDC_CLIENT_SECRET"), clientSecret)
    }

    @Test
    fun `any of the other four OIDC settings without the issuer stops the api`() {
        for (name in OidcSettings.WITH_ISSUER) {
            assertStops(mapOf(name to oidcEnv.getValue(name)), listOf(name, "ARCHIVE_OIDC_ISSUER"), oidcEnv.getValue(name))
        }
        assertStops(oidcEnv - "ARCHIVE_OIDC_ISSUER", OidcSettings.WITH_ISSUER + "ARCHIVE_OIDC_ISSUER", null)
    }

    @Test
    fun `OIDC with local sign-in stops the api wherever it listens, and bad OIDC settings stop it off loopback too, and good ones give the OIDC client`() {
        for (bindHost in listOf("127.0.0.1", "0.0.0.0")) {
            val both = oidcEnv + ("ARCHIVE_DEV_ACCOUNT" to "owner@example.com:owner")
            val error = assertFailsWith<IllegalArgumentException>(bindHost) { AccountResolvers.pick(both::get, bindHost, false, webOrigins) {} }
            assertTrue("ARCHIVE_DEV_ACCOUNT" in error.message.orEmpty() && "ARCHIVE_OIDC_ISSUER" in error.message.orEmpty(), error.message)
            assertFalse("owner@example.com" in error.message.orEmpty(), error.message)
            val badId = oidcEnv + ("ARCHIVE_OIDC_CLIENT_ID" to "Bad")
            assertFailsWith<IllegalArgumentException>(bindHost) { AccountResolvers.pick(badId::get, bindHost, false, webOrigins) {} }
        }
        val logs = mutableListOf<String>()
        val signIn = AccountResolvers.pick(oidcEnv::get, "0.0.0.0", true, webOrigins) { logs += it }
        assertIs<OidcResolver>(signIn.resolver)
        assertEquals("https://app.gahyki.com/api/oauth2", assertNotNull(signIn.oidc).settings.issuer)
        assertEquals(emptyList(), logs)
        assertSame(RefuseEveryone, AccountResolvers.pick(emptyMap<String, String>()::get, "127.0.0.1", false, webOrigins) {}.resolver)
    }
}
