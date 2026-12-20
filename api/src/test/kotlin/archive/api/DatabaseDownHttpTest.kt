package archive.api

import archive.api.testing.ApiHttpTest
import archive.api.testing.TestAccounts
import archive.api.testing.TestDatabase
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.TestPropertySource
import kotlin.test.Test
import kotlin.test.assertEquals

/** A database that stops answering gets 503 database_unavailable, which the web retries, never a 500. */
@TestPropertySource(properties = ["archive.test.app=database-down"])
class DatabaseDownHttpTest : ApiHttpTest() {
    @Autowired
    lateinit var jdbc: JdbcClient

    private fun admin(vararg statements: String) = TestDatabase.connect(TestDatabase.adminUrl!!).use { connection ->
        statements.forEach { connection.createStatement().execute(it) }
    }

    @Test
    fun `while Postgres refuses connections, reads and writes answer 503, and the api recovers after`() {
        val name = jdbc.sql("select current_database()").query(String::class.java).single()
        admin(
            "alter database $name allow_connections false",
            "select pg_terminate_backend(pid) from pg_stat_activity where datname = '$name' and pid <> pg_backend_pid()",
        )
        try {
            // Dead connections fail at once; once the pool has none, no new one comes in time (5 s).
            repeat(2) {
                val read = http.get("/api/folders", TestAccounts.headers(TestAccounts.OWNER))
                assertEquals(503, read.status, read.toString())
                assertEquals("database_unavailable", read.errorCode())
            }
            val write = http.post(
                "/api/folders",
                """{"parentId":"00000000-0000-4000-8000-000000000001","name":"Trips"}""",
                TestAccounts.headers(TestAccounts.OWNER, origin = true),
            )
            assertEquals(503, write.status, write.toString())
            assertEquals("database_unavailable", write.errorCode())
        } finally {
            admin("alter database $name allow_connections true")
        }
        // The pool drops each dead connection as a request finds it (it holds at most 5); then the api answers again.
        val after = (1..6).map { http.get("/api/folders", TestAccounts.headers(TestAccounts.OWNER)).status }
        assertEquals(200, after.last(), after.toString())
    }
}
