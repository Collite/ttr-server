// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.endpoints

import org.tatrman.charon.core.AdbcReader
import org.tatrman.charon.core.ConnectionHandle
import org.tatrman.charon.core.DbConnectionProvider
import org.tatrman.charon.core.DbDialect
import org.tatrman.charon.core.DbTypeMapping
import org.tatrman.charon.core.Integrity
import org.tatrman.charon.core.LocationKind
import org.tatrman.charon.core.Source
import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.ipc.ArrowReader
import org.slf4j.LoggerFactory
import org.tatrman.transfer.v1.DescribeResult
import java.sql.Connection
import java.sql.SQLException
import java.sql.Statement

private val log = LoggerFactory.getLogger(JdbcAdbcReader::class.java)

/**
 * The JDBC implementation of [AdbcReader] (Stage 2.1 T5). Extracts
 * `schema.table` to a streaming Arrow [Source] via [JdbcArrowReader], and
 * answers [describe] from the catalog. Rows are read for that only where the
 * declaration of a decimal column does not tell its type ([OpenDecimal]).
 *
 * Table-level reads only — `SELECT * FROM <qualified>` with no predicate (no
 * query-path bypass; contracts §5 security note). The qualified name is built
 * from quoted identifiers ([DbTypeMapping.qualify]); the connection's
 * allow-list (read + schema) is enforced upstream in the executor before this
 * is reached.
 */
class JdbcAdbcReader(
    private val provider: DbConnectionProvider,
    private val parentAllocator: BufferAllocator,
) : AdbcReader {
    override fun source(
        handle: ConnectionHandle,
        schema: String,
        table: String,
        chunkRows: Int,
        allocator: BufferAllocator?,
    ): Source =
        object : Source {
            override fun open(): ArrowReader {
                val conn = provider.open(handle)
                var giveBack: () -> Unit = { conn.close() }
                try {
                    // A real server-side cursor needs autoCommit OFF: Hikari hands
                    // out autoCommit=true connections (Stage 2.2 write contract), and
                    // with autoCommit on the PG driver IGNORES fetchSize and buffers
                    // the whole ResultSet client-side — defeating the bounded-memory
                    // guarantee this reader exists to provide. Flip it for the read
                    // and restore it when the connection returns to the pool.
                    val priorAutoCommit = conn.autoCommit
                    giveBack = { restoreAndClose(conn, priorAutoCommit) }
                    if (priorAutoCommit) conn.autoCommit = false
                    val stmt = conn.createStatement()
                    giveBack = {
                        try {
                            stmt.close()
                        } finally {
                            restoreAndClose(conn, priorAutoCommit)
                        }
                    }
                    // Chunked cursor — the driver streams rather than
                    // buffering the whole result (the fetch size is the
                    // hint, honoured best-effort by each driver). The reader
                    // changes it on the way, to follow the width of the rows.
                    val name = DbTypeMapping.qualify(schema, table, handle.dialect)
                    val decimals = decimalsOf(conn, stmt, name, handle.dialect)
                    stmt.fetchSize = FetchSize(chunkRows).rows
                    val all = "SELECT * FROM $name"
                    val rs = withinDriverLimit { stmt.executeQuery(all) }
                    // Build the Arrow schema from the result metadata — may throw
                    // UnmappableTypeException (→ FAILED_PRECONDITION in the executor).
                    val arrowSchema = schemaWith(rs.metaData, decimals)
                    return JdbcArrowReader(
                        allocator ?: parentAllocator,
                        rs,
                        arrowSchema,
                        chunkRows,
                        onClose = giveBack,
                    )
                } catch (e: Throwable) {
                    // The caller gets no reader that it could close. An Error counts too: without this, memory that
                    // runs out here would cost the pool a connection for good. Closing the statement closes its rows.
                    try {
                        giveBack()
                    } catch (again: Throwable) {
                        e.addSuppressed(again)
                    }
                    throw e
                }
            }

            override fun kind(): LocationKind = LocationKind.DB_TABLE

            override fun ref(): String = "${handle.id}:$schema.$table"
        }

    /**
     * What the amounts of the table need, where its declaration does not say it. The look and the read that follows are
     * one transaction that sees one state of the table, so that the type fits the rows that are read.
     */
    private fun decimalsOf(
        conn: Connection,
        stmt: Statement,
        table: String,
        dialect: DbDialect,
    ): DecimalTypes {
        if (dialect != DbDialect.POSTGRES) return emptyMap()
        val columns = withinDriverLimit { stmt.executeQuery("SELECT * FROM $table WHERE 1=0") }
        val open = columns.use { openDecimals(it.metaData, dialect) }
        if (open.isEmpty()) return emptyMap()
        conn.rollback()
        stmt.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ")
        return lookAtDecimals(stmt, table, open)
    }

    /** Return a read connection to the pool, rolling back the read-only
     *  transaction and restoring the pool's autoCommit default first. */
    private fun restoreAndClose(
        conn: java.sql.Connection,
        priorAutoCommit: Boolean,
    ) {
        if (priorAutoCommit) {
            runCatching { conn.rollback() }
            runCatching { conn.autoCommit = true }
        }
        conn.close()
    }

    override fun describe(
        handle: ConnectionHandle,
        schema: String,
        table: String,
    ): DescribeResult {
        val conn = provider.open(handle)
        val name = DbTypeMapping.qualify(schema, table, handle.dialect)
        // A table that is there, and whose amounts cannot be looked at, must not be answered as absent.
        var found = false
        return try {
            conn.createStatement().use { stmt ->
                // `WHERE 1=0` returns the column metadata with no rows — the
                // cheap "schema + exists" probe (Pythia PD-5). Absent table /
                // no access throws SQLException → exists = false.
                val rs = stmt.executeQuery("SELECT * FROM $name WHERE 1=0")
                rs.use {
                    found = true
                    val open = openDecimals(rs.metaData, handle.dialect)
                    val decimals = conn.createStatement().use { lookAtDecimals(it, name, open) }
                    val arrowSchema = schemaWith(rs.metaData, decimals)
                    DescribeResult
                        .newBuilder()
                        .setExists(true)
                        .setSchemaFingerprint(Integrity.fingerprint(arrowSchema))
                        .setSchemaJson(arrowSchema.toString())
                        .setRowCount(-1L)
                        .setRowCountExact(false)
                        .setSizeBytes(-1L)
                        .build()
                }
            }
        } catch (e: SQLException) {
            if (found) throw e
            log.debug("describe({}.{}) on conn {}: {}", schema, table, handle.id, e.message)
            DescribeResult.newBuilder().setExists(false).build()
        } finally {
            conn.close()
        }
    }
}
