// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

/** Plain JDBC: a workflow run's row and its engine instance are written on one connection, which is the engine's. */
fun Connection.exec(
    sql: String,
    vararg args: Any?,
): Int =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeUpdate()
    }

fun <T> Connection.query(
    sql: String,
    vararg args: Any?,
    read: (ResultSet) -> T,
): List<T> =
    prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(read(rows)) } }
    }

/**
 * One transaction at READ COMMITTED, whatever the pool's level is. What locks a run's row reads what was committed
 * while it waited; at REPEATABLE READ it would fail there with 40001.
 */
fun <T> DataSource.readCommitted(block: (Connection) -> T): T =
    connection.use { c ->
        c.autoCommit = false
        c.transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
        try {
            block(c).also { c.commit() }
        } catch (e: Throwable) {
            runCatching { c.rollback() }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

/** PostgreSQL stores this character in neither text nor jsonb. */
internal val NUL = Char(0)

/** An exception's text as the ledger can hold it: without NUL, and cut. */
internal fun storable(text: String): String = text.filter { it != NUL }.take(MAX_ERROR)

private const val MAX_ERROR = 500
