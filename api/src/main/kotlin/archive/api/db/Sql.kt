package archive.api.db

import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The Postgres errors routes turn into answers. */
object PgErrors {
    private const val UNIQUE_VIOLATION = "23505"
    private const val FOREIGN_KEY_VIOLATION = "23503"

    fun isUniqueViolation(error: Throwable): Boolean = sqlState(error) == UNIQUE_VIOLATION

    fun isForeignKeyViolation(error: Throwable): Boolean = sqlState(error) == FOREIGN_KEY_VIOLATION

    private fun sqlState(error: Throwable): String? =
        generateSequence(error) { it.cause }.take(20).filterIsInstance<SQLException>().firstOrNull()?.sqlState
}

enum class RowLock(val sql: String) {
    NONE(""),
    FOR_UPDATE("for update"),
    FOR_KEY_SHARE("for key share"),
}

fun <T : Any> TransactionTemplate.inTransaction(work: () -> T): T = checkNotNull(execute { work() })

/** The clock to the millisecond: the precision AssetOrder compares and the columns keep. */
fun Clock.nowMillis(): Instant = instant().truncatedTo(ChronoUnit.MILLIS)

fun Instant.forDb(): OffsetDateTime = atOffset(ZoneOffset.UTC)

/** For `cast(:ids as uuid[])`: the driver sends a String array as text[]. */
fun uuidArray(ids: Collection<UUID>): Array<String> = ids.map { it.toString() }.toTypedArray()

fun ResultSet.uuid(column: String): UUID = getObject(column, UUID::class.java)

fun ResultSet.uuidOrNull(column: String): UUID? = getObject(column, UUID::class.java)

fun ResultSet.instant(column: String): Instant = getObject(column, OffsetDateTime::class.java).toInstant()

fun ResultSet.instantOrNull(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

fun ResultSet.intOrNull(column: String): Int? = (getObject(column) as Number?)?.toInt()
