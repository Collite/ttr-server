// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import java.sql.Statement
import org.tatrman.automation.bundle.ManifestColumn
import java.math.BigDecimal
import java.sql.Connection
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.ValueException

/** Immutable, typed rows. The schema exists even for zero rows and all-null columns. */
data class Table(
    val columns: List<ManifestColumn>,
    val rows: List<List<Any?>>,
) {
    init {
        require(columns.map { it.name }.distinct().size == columns.size)
        require(rows.all { it.size == columns.size })
    }
}

data class BoundValue(
    val type: String,
    val value: Any?,
)

fun quoted(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

/** What the database's numbers can hold. Its driver binds one with more digits as a null, without a word. */
internal const val MAX_DIGITS = 38

/** This number as it can be bound; one with too many digits is refused, by the name of [what] it is. */
internal fun BigDecimal.bindable(what: String): BigDecimal {
    if (wholeDigits + scale().coerceAtLeast(0) > MAX_DIGITS) {
        throw ValueException("$what has more than $MAX_DIGITS digits", FailureCode.OWN)
    }
    return written
}

/** The digits before the point. Counted, and not written out: a short text can stand for a number of any length. */
private val BigDecimal.wholeDigits: Long
    get() = if (signum() == 0) 0 else (precision().toLong() - scale()).coerceAtLeast(0)

/** The same number without a power of ten, which the driver does not take. */
private val BigDecimal.written: BigDecimal get() = if (scale() < 0) setScale(0) else this

/** Prepared JDBC only; no values are interpolated into SQL. */
object JdbcTables {
    fun query(
        connection: Connection,
        sql: String,
        bindings: Map<String, BoundValue>,
        /** Is given the statement before it runs. */
        started: (Statement) -> Unit = {},
    ): Table {
        val values = mutableListOf<Any?>()
        val prepared =
            SqlParameters.rewrite(sql) { name ->
                val value = requireNotNull(bindings[name]) { "unbound parameter $name" }
                values += (value.value as? BigDecimal)?.bindable("the parameter $name") ?: value.value
                "?"
            }
        connection.prepareStatement(prepared).use { st ->
            started(st)
            values.forEachIndexed { i, value ->
                st.setObject(i + 1, if (value is java.time.Instant) value.atOffset(java.time.ZoneOffset.UTC) else value)
            }
            st.executeQuery().use { rs ->
                val md = rs.metaData
                val columns =
                    (1..md.columnCount).map { i ->
                        ManifestColumn(
                            md.getColumnLabel(i),
                            if (md.getColumnTypeName(i).equals("HUGEINT", ignoreCase = true)) {
                                "decimal" // Preserve DuckDB's 128-bit integer SUM.
                            } else {
                                when (md.getColumnType(i)) {
                                    Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> "int"
                                    Types.NUMERIC, Types.DECIMAL -> "decimal"
                                    Types.REAL, Types.FLOAT, Types.DOUBLE -> "float"
                                    Types.BIT, Types.BOOLEAN -> "bool"
                                    Types.DATE -> "date"
                                    Types.TIMESTAMP_WITH_TIMEZONE -> "timestamptz"
                                    Types.TIMESTAMP -> "timestamp"
                                    else -> "text"
                                }
                            },
                        )
                    }
                val rows = mutableListOf<List<Any?>>()
                while (rs.next()) {
                    rows +=
                        columns.mapIndexed { i, c ->
                            val value =
                                when (c.type) {
                                    "int" -> rs.getLong(i + 1)
                                    "decimal" -> rs.getBigDecimal(i + 1)
                                    "float" -> rs.getDouble(i + 1)
                                    "bool" -> rs.getBoolean(i + 1)
                                    "date" -> rs.getObject(i + 1, LocalDate::class.java)
                                    "timestamp" -> rs.getObject(i + 1, LocalDateTime::class.java)
                                    "timestamptz" ->
                                        rs
                                            .getObject(
                                                i + 1,
                                                OffsetDateTime::class.java,
                                            )?.withOffsetSameInstant(java.time.ZoneOffset.UTC)
                                    else -> rs.getString(i + 1)
                                }
                            if (rs.wasNull()) null else value
                        }
                }
                return Table(columns, rows)
            }
        }
    }
}

internal object DuckDb {
    const val UTC = "SET TimeZone = 'UTC'"

    /** A database that reads no file and no network, loads no extension, and stays so. */
    val CLOSED =
        listOf(
            UTC,
            "SET autoinstall_known_extensions = false",
            "SET autoload_known_extensions = false",
            "SET enable_external_access = false",
            "SET lock_configuration = true",
        )
}

/**
 * A [text] without the blanks at its end. A column of a fixed width fills its texts up with them, and the database it is
 * in does not count them where it compares; the databases of this service do. A text without such blanks is not copied.
 */
internal fun unpadded(text: String): String = if (text.endsWith(' ')) text.trimEnd(' ') else text

/** The same for the values that a statement in a database of this service is given: two texts are compared by one rule. */
internal fun unpadded(values: Map<String, BoundValue>): Map<String, BoundValue> =
    values.mapValues { (_, given) ->
        (given.value as? String)?.let { given.copy(value = unpadded(it)) } ?: given
    }

/** One in-memory database per run. It contains only governed door results. */
class DuckDbCombiner(
    settings: List<String> = listOf(DuckDb.UTC),
    /** Whether texts are loaded and bound without the blanks at their end: see [unpadded]. */
    private val unpadded: Boolean = false,
    open: () -> Connection = { java.sql.DriverManager.getConnection("jdbc:duckdb:") },
) : AutoCloseable {
    private val connection = open().also { db -> db.createStatement().use { settings.forEach(it::execute) } }

    @Volatile
    private var running: Statement? = null

    /** Stops the statement that runs, from another thread; it ends with an error. Nothing happens when none does. */
    fun cancel() {
        runCatching { running?.cancel() }
    }

    @Synchronized fun load(
        name: String,
        table: Table,
    ) {
        val ddl =
            table.columns.mapIndexed { i, c ->
                quoted(c.name) + " " +
                    when (c.type.lowercase()) {
                        "int", "integer", "bigint" -> "BIGINT"
                        "decimal", "numeric" -> {
                            "DECIMAL($MAX_DIGITS,${scale(
                                name,
                                c.name,
                                table.rows.mapNotNull { it[i] as? BigDecimal },
                            )})"
                        }
                        "float", "double", "real" -> "DOUBLE"
                        "bool", "boolean" -> "BOOLEAN"
                        "date" -> "DATE"
                        "timestamp", "datetime" -> "TIMESTAMP"
                        "timestamptz" -> "TIMESTAMPTZ"
                        else -> "VARCHAR"
                    }
            }
        connection.createStatement().use { it.execute("CREATE TABLE ${quoted(name)} (${ddl.joinToString()})") }
        if (table.rows.isEmpty()) return
        val insert = "INSERT INTO ${quoted(name)} VALUES (${table.columns.joinToString { "?" }})"
        connection.prepareStatement(insert).use { st ->
            running = st
            // The driver keeps a batch until it is sent, and with it the copies of the texts that are made shorter.
            table.rows.chunked(ROWS_AT_ONCE).forEach { rows ->
                rows.forEach { row ->
                    row.forEachIndexed { i, v ->
                        st.setObject(
                            i + 1,
                            when (v) {
                                is BigDecimal -> v.written
                                is String -> if (unpadded) unpadded(v) else v
                                else -> v
                            },
                        )
                    }
                    st.addBatch()
                }
                st.executeBatch()
            }
        }
    }

    /** The digits after the point that all of [numbers] need; their column has one type for all. */
    private fun scale(
        table: String,
        column: String,
        numbers: List<BigDecimal>,
    ): Int {
        val scale = numbers.maxOfOrNull { it.scale().coerceAtLeast(0) } ?: 0
        val whole = numbers.maxOfOrNull { it.wholeDigits } ?: 0
        if (whole + scale > MAX_DIGITS) {
            throw ValueException(
                "the column $column of $table needs numbers of more than $MAX_DIGITS digits",
                FailureCode.OWN,
            )
        }
        return scale
    }

    @Synchronized fun query(
        sql: String,
        bindings: Map<String, BoundValue>,
    ): Table = JdbcTables.query(connection, sql, if (unpadded) unpadded(bindings) else bindings) { running = it }

    override fun close() {
        connection.close()
    }

    internal companion object {
        /** So many rows of a table are open in the driver at the most. */
        const val ROWS_AT_ONCE = 1000
    }
}
