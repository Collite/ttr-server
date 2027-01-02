// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.AdbcWriter
import org.tatrman.charon.core.CommitUnknownException
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.DbTypeMapping
import org.tatrman.charon.core.DbWritePreconditionException
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.Target
import org.tatrman.charon.core.WriteRefusedException
import org.apache.arrow.vector.BigIntVector
import org.apache.arrow.vector.BitVector
import org.apache.arrow.vector.DateDayVector
import org.apache.arrow.vector.DecimalVector
import org.apache.arrow.vector.FieldVector
import org.apache.arrow.vector.Float4Vector
import org.apache.arrow.vector.Float8Vector
import org.apache.arrow.vector.IntVector
import org.apache.arrow.vector.SmallIntVector
import org.apache.arrow.vector.TimeStampMicroTZVector
import org.apache.arrow.vector.TimeStampMicroVector
import org.apache.arrow.vector.TinyIntVector
import org.apache.arrow.vector.VarBinaryVector
import org.apache.arrow.vector.VarCharVector
import org.apache.arrow.vector.VectorSchemaRoot
import org.apache.arrow.vector.types.pojo.ArrowType
import org.apache.arrow.vector.types.pojo.Field
import org.apache.arrow.vector.types.pojo.Schema
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLWarning
import org.slf4j.LoggerFactory
import org.tatrman.transfer.v1.DbWriteMode
import java.math.BigDecimal
import java.sql.Connection
import java.sql.Date
import java.sql.PreparedStatement
import java.sql.ResultSetMetaData
import java.sql.SQLException
import java.sql.Timestamp
import java.sql.Types
import java.time.LocalDate

private val log = LoggerFactory.getLogger(JdbcAdbcWriter::class.java)

/**
 * The JDBC implementation of [AdbcWriter] (Stage 2.2). Ingests an Arrow stream
 * into `schema.table` in a **single transaction** (contracts §1 no-partial-write):
 *
 *   - **CREATE** — fail if the table exists ([DbWritePreconditionException] →
 *     `FAILED_PRECONDITION`); else `CREATE TABLE` from the Arrow schema
 *     ([DbTypeMapping.createTableDdl]; unmappable column → `FAILED_PRECONDITION`).
 *   - **REPLACE** — `DROP TABLE IF EXISTS` + `CREATE` + insert, all inside the
 *     one transaction; both PG and MSSQL have transactional DDL, so a reader
 *     sees the **old table until COMMIT, then the new** — never partial.
 *   - **APPEND** — the table must exist; its schema must match the source
 *     (name + Arrow type per column), else `FAILED_PRECONDITION` naming the
 *     column; rows are inserted into the existing table.
 *
 * A mid-stream fault rolls the whole transaction back ([Target.discard]).
 */
class JdbcAdbcWriter(
    private val provider: DbConnectionProvider,
    private val insertBatchRows: Int = 1_000,
) : AdbcWriter {
    override fun target(
        handle: ConnectionHandle,
        schema: String,
        table: String,
        writeMode: DbWriteMode,
    ): Target =
        object : Target {
            override fun begin(arrowSchema: Schema): Any {
                val qualified = DbTypeMapping.qualify(schema, table, handle.dialect)
                val conn = provider.open(handle)
                try {
                    conn.autoCommit = false
                    when (writeMode) {
                        DbWriteMode.CREATE -> {
                            if (tableExists(conn, qualified)) {
                                throw DbWritePreconditionException(schema, table, "table already exists (CREATE)")
                            }
                            execute(conn, DbTypeMapping.createTableDdl(arrowSchema, handle.dialect, qualified))
                        }
                        DbWriteMode.REPLACE -> {
                            execute(conn, "DROP TABLE IF EXISTS $qualified")
                            execute(conn, DbTypeMapping.createTableDdl(arrowSchema, handle.dialect, qualified))
                        }
                        DbWriteMode.APPEND -> {
                            if (!tableExists(conn, qualified)) {
                                throw DbWritePreconditionException(schema, table, "table does not exist (APPEND)")
                            }
                            assertAppendCompatible(conn, qualified, arrowSchema, schema, table)
                        }
                        DbWriteMode.DB_WRITE_MODE_UNSPECIFIED, DbWriteMode.UNRECOGNIZED ->
                            throw DbWritePreconditionException(schema, table, "db_write_mode unspecified")
                    }
                    val insert = prepareInsert(conn, qualified, arrowSchema, handle.dialect)
                    return DbWriteReceipt(conn, insert, arrowSchema, schema, table)
                } catch (e: Throwable) {
                    runCatching { conn.rollback() }
                    runCatching { conn.close() }
                    throw if (e is SQLException) beforeTheCommit(e, ref()) else e
                }
            }

            override fun writeBatch(
                receipt: Any,
                root: VectorSchemaRoot,
            ) {
                val r = receipt as DbWriteReceipt
                val ps = r.insert
                for (row in 0 until root.rowCount) {
                    for (col in 0 until root.fieldVectors.size) {
                        bindCell(ps, col + 1, root.fieldVectors[col], row)
                    }
                    ps.addBatch()
                    r.pending++
                    r.pendingBytes += driverRowBytes(root.fieldVectors, row)
                    if (r.pending >= insertBatchRows || r.pendingBytes >= DRIVER_ROWS_BYTES) {
                        insertPending(r, ref())
                    }
                }
            }

            override fun commit(receipt: Any): Any {
                val r = receipt as DbWriteReceipt
                try {
                    if (r.pending > 0) insertPending(r, ref())
                    commitSeen(r.conn, ref())
                } finally {
                    r.close()
                }
                return DbCommitReceipt("${handle.id}:$schema.$table")
            }

            override fun discard(receipt: Any) {
                val r = receipt as? DbWriteReceipt ?: return
                try {
                    r.conn.rollback()
                } catch (e: SQLException) {
                    log.debug("discard: rollback on {}.{} failed: {}", schema, table, e.message)
                } finally {
                    r.close()
                }
            }

            override fun kind(): LocationKind = LocationKind.DB_TABLE

            override fun ref(): String = "${handle.id}:$schema.$table"
        }

    /** Sends the waiting rows. */
    private fun insertPending(
        r: DbWriteReceipt,
        target: String,
    ) {
        try {
            r.insert.executeBatch()
        } catch (e: SQLException) {
            throw beforeTheCommit(e, target)
        }
        r.pending = 0
        r.pendingBytes = 0
    }

    /**
     * A failure before the commit was sent leaves nothing behind. Unless the session is gone, the database has refused
     * the write, and [e] becomes a refusal.
     */
    private fun beforeTheCommit(
        e: SQLException,
        target: String,
    ): Exception {
        val state = e.sqlState
        return if (state == null || SESSION_LOST.any(state::startsWith)) e else WriteRefusedException(target, e)
    }

    /**
     * Commits, and returns only when the transaction was committed. Once the commit is sent, every failure means that
     * nobody knows what became of the rows, unless the database itself has proved that it refused ([provesRefusal]).
     *
     * After a COMMIT refused with SQLSTATE 26000, or because a cached plan has changed, the PostgreSQL driver sends it
     * again by itself. That one finds no transaction, and the database answers with a warning and success. The warning
     * counts only when the server's own COMMIT gives it: a trigger can raise the same code and still be committed.
     */
    private fun commitSeen(
        conn: Connection,
        target: String,
    ) {
        conn.clearWarnings()
        val warnings =
            try {
                conn.commit()
                generateSequence(conn.warnings) { it.nextWarning }.toList()
            } catch (e: Exception) {
                throw if (provesRefusal(e)) WriteRefusedException(target, e) else CommitUnknownException(target, e)
            } catch (e: Error) {
                throw CommitUnknownException(target, e)
            }
        val noTransaction = warnings.firstOrNull { it.sqlState == NO_TRANSACTION } ?: return
        val routine = (noTransaction as? PSQLWarning)?.serverErrorMessage?.routine
        throw if (routine == COMMIT_ROUTINE) {
            val said = SQLException("the database refused the commit", NO_TRANSACTION, noTransaction)
            WriteRefusedException(target, said)
        } else {
            CommitUnknownException(target, noTransaction)
        }
    }

    /** A plain ERROR of a class that speaks about the transaction's own work, never about a connection or a pooler. */
    private fun provesRefusal(e: Exception): Boolean {
        val said = (e as? PSQLException)?.serverErrorMessage ?: return false
        val state = said.sqlState ?: return false
        return said.severity == "ERROR" && state.take(2) in REFUSAL_CLASSES && state != COMPLETION_UNKNOWN
    }

    private fun prepareInsert(
        conn: Connection,
        qualified: String,
        schema: Schema,
        dialect: org.tatrman.charon.core.DbDialect,
    ): PreparedStatement {
        val cols = schema.fields.joinToString(", ") { DbTypeMapping.quoteIdent(it.name, dialect) }
        val placeholders = schema.fields.joinToString(", ") { "?" }
        return conn.prepareStatement("INSERT INTO $qualified ($cols) VALUES ($placeholders)")
    }

    private fun tableExists(
        conn: Connection,
        qualified: String,
    ): Boolean {
        // PostgreSQL refuses every later statement of a transaction in which one has failed, the CREATE TABLE too.
        // Back to here, the transaction goes on. Not released: the SQL Server driver has no release.
        val beforeTheLook = conn.setSavepoint()
        return try {
            conn.createStatement().use { it.executeQuery("SELECT 1 FROM $qualified WHERE 1=0").close() }
            true
        } catch (e: SQLException) {
            // Only a genuine "table/view not found" means absent. A permission
            // error, lock timeout, or dropped connection must NOT be silently
            // read as "table does not exist" (it would mis-report APPEND
            // preconditions and mask real faults) — rethrow those.
            if (e.sqlState !in TABLE_NOT_FOUND_SQL_STATES) throw e
            conn.rollback(beforeTheLook)
            false
        }
    }

    private fun assertAppendCompatible(
        conn: Connection,
        qualified: String,
        source: Schema,
        schemaName: String,
        table: String,
    ) {
        val existing =
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT * FROM $qualified WHERE 1=0").use { rs -> targetColumns(rs.metaData) }
            }
        if (existing.size != source.fields.size) {
            throw DbWritePreconditionException(
                schemaName,
                table,
                "APPEND column count ${source.fields.size} != existing ${existing.size}",
            )
        }
        source.fields.forEachIndexed { i, sf ->
            val column = existing[i]
            if (sf.name != column.name || !column.takes(sf)) {
                throw DbWritePreconditionException(
                    schemaName,
                    table,
                    "APPEND column '${sf.name}' (${sf.type}) is incompatible with existing '${column.name}' (${column.type})",
                )
            }
        }
    }

    /** A column of the table that is appended to. [type] is for a message, and a decimal has its own digits there. */
    private class TargetColumn(
        val name: String,
        val type: String,
        val takes: (Field) -> Boolean,
    )

    /**
     * A decimal goes into any decimal column that keeps its decimals. The database refuses an amount that is too large.
     * That both have one Arrow type says nothing: `numeric(5,-2)` has the one of `numeric(5,5)`.
     */
    private fun targetColumns(md: ResultSetMetaData): List<TargetColumn> =
        DbTypeMapping.schemaFromMetadata(md).fields.mapIndexed { i, field ->
            val idx = i + 1
            if (field.type is ArrowType.Decimal) {
                TargetColumn(field.name, DbTypeMapping.declaredDecimal(md, idx)) { source ->
                    (source.type as? ArrowType.Decimal)?.let { DbTypeMapping.keepsDecimals(md, idx, it.scale) } ?: false
                }
            } else {
                TargetColumn(field.name, field.type.toString()) { it.type == field.type }
            }
        }

    private fun execute(
        conn: Connection,
        sql: String,
    ) {
        conn.createStatement().use { it.execute(sql) }
    }

    private fun bindCell(
        ps: PreparedStatement,
        idx: Int,
        vec: FieldVector,
        row: Int,
    ) {
        if (vec.isNull(row)) {
            ps.setNull(idx, sqlTypeOf(vec))
            return
        }
        when (vec) {
            is TinyIntVector -> ps.setInt(idx, vec.get(row).toInt())
            is SmallIntVector -> ps.setInt(idx, vec.get(row).toInt())
            is IntVector -> ps.setInt(idx, vec.get(row))
            is BigIntVector -> ps.setLong(idx, vec.get(row))
            is Float4Vector -> ps.setFloat(idx, vec.get(row))
            is Float8Vector -> ps.setDouble(idx, vec.get(row))
            is DecimalVector -> ps.setBigDecimal(idx, vec.getObject(row) as BigDecimal)
            is BitVector -> ps.setBoolean(idx, vec.get(row) != 0)
            is VarCharVector -> ps.setString(idx, String(vec.get(row), Charsets.UTF_8))
            is DateDayVector -> ps.setDate(idx, Date.valueOf(LocalDate.ofEpochDay(vec.get(row).toLong())))
            is TimeStampMicroVector -> ps.setTimestamp(idx, timestampOf(vec.get(row)))
            is TimeStampMicroTZVector -> ps.setTimestamp(idx, timestampOf(vec.get(row)))
            is VarBinaryVector -> ps.setBytes(idx, vec.get(row))
            else -> error("JdbcAdbcWriter: no bind for ${vec.javaClass.simpleName}")
        }
    }

    private fun timestampOf(micros: Long): Timestamp {
        // Reconstruct via Instant with floor arithmetic so pre-1970 (negative)
        // micros round towards the correct second and the nanos field stays
        // non-negative.
        val secs = Math.floorDiv(micros, 1_000_000L)
        val microOfSec = Math.floorMod(micros, 1_000_000L)
        return Timestamp.from(java.time.Instant.ofEpochSecond(secs, microOfSec * 1_000L))
    }

    private fun sqlTypeOf(vec: FieldVector): Int =
        when (vec) {
            is TinyIntVector, is SmallIntVector -> Types.SMALLINT
            is IntVector -> Types.INTEGER
            is BigIntVector -> Types.BIGINT
            is Float4Vector -> Types.REAL
            is Float8Vector -> Types.DOUBLE
            is DecimalVector -> Types.NUMERIC
            is BitVector -> Types.BOOLEAN
            is VarCharVector -> Types.VARCHAR
            is DateDayVector -> Types.DATE
            is TimeStampMicroVector -> Types.TIMESTAMP
            is TimeStampMicroTZVector -> Types.TIMESTAMP_WITH_TIMEZONE
            is VarBinaryVector -> Types.VARBINARY
            else -> Types.OTHER
        }
}

/** Threaded through [Target.begin] → `writeBatch` → `commit`/`discard`. Owns
 *  the transaction's [Connection] + the prepared `INSERT`. */
private data class DbWriteReceipt(
    val conn: Connection,
    val insert: PreparedStatement,
    val arrowSchema: Schema,
    val schemaName: String,
    val table: String,
    var pending: Int = 0,
    var pendingBytes: Long = 0,
) {
    fun close() {
        runCatching { insert.close() }
        runCatching { conn.close() }
    }
}

private data class DbCommitReceipt(
    val target: String,
)

/** SQLStates meaning "the target table is not there", across the drivers
 *  Charon's DB edges support + the H2 test driver (values verified, not the
 *  vendor error codes):
 *    - PostgreSQL `42P01` (undefined_table),
 *    - SQL Server (mssql-jdbc) `S0002` / X/Open `42S02` (invalid object name),
 *    - H2 `42S04` (table or view not found) and `90079` (schema not found —
 *      a missing schema implies the table is absent too).
 *  Any *other* SQLState from the existence probe (permission denied, lock
 *  timeout, connection drop) is a real fault and is rethrown rather than read
 *  as "absent". */
private val TABLE_NOT_FOUND_SQL_STATES = setOf("42P01", "42S02", "S0002", "42S04", "90079")

/** SQLSTATEs of a session that has ended: a lost connection, a shutdown by the server, and its idle timeouts. */
private val SESSION_LOST = setOf("08", "57P0", "25P03", "25P04")

/**
 * SQLSTATE classes that prove a refused commit: feature, data, constraint, prepared statement, rollback, access rule,
 * view check, PL/pgSQL. Not among them are the classes that a lost server or a pooler can report as well, such as 08,
 * 25, 53, 57, 58 and XX. The unit page lists them too.
 */
private val REFUSAL_CLASSES = setOf("0A", "22", "23", "26", "40", "42", "44", "P0")

/** Class 40, but it says that nobody knows whether the statement was completed. */
private const val COMPLETION_UNKNOWN = "40003"

/** The function of the PostgreSQL server that carries out a COMMIT. */
private const val COMMIT_ROUTINE = "EndTransactionBlock"

/** PostgreSQL: no transaction is active. */
private const val NO_TRANSACTION = "25P01"
