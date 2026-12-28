// SPDX-License-Identifier: Apache-2.0
package org.tatrman.charon.core

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap

/**
 * The JDBC connection seam (charon/architecture.md §2). Resolves a
 * [ConnectionHandle] to a live [Connection]. Behind it sits a per-connection
 * pool; the [AdbcReader]/[AdbcWriter] (the DB endpoints) borrow and return
 * connections through it.
 *
 * Abstracted as an interface so unit tests inject an in-JVM H2 provider (no
 * external infra) while production uses [HikariConnectionProvider] (a
 * `HikariDataSource` per connection id). This is the "mocked ADBC-JDBC driver"
 * seam of the Stage 2.1 spike — both the H2 test driver and the real PG/MSSQL
 * drivers sit behind it.
 */
interface DbConnectionProvider : AutoCloseable {
    /** Borrow a connection for [handle]; the caller closes it (returns it to
     *  the pool). */
    fun open(handle: ConnectionHandle): Connection

    override fun close() {}
}

/** The PostgreSQL driver's setting for the most bytes of one fetch. Its error has this name in it. */
internal const val DRIVER_LIMIT_NAME = "maxResultBuffer"

/**
 * A fetch is asked for before its rows are known. When the rows suddenly grow wide it could fill the heap, and with it
 * every other move would fail. One cell of this size still passes.
 */
private const val DRIVER_LIMIT_BYTES = 64L * 1024 * 1024

/** A fetch was larger than the driver may keep. The driver has given its connection up; the pool makes a new one. */
class RowsTooWideException(
    cause: SQLException,
) : RuntimeException("the rows of the table are too wide: ${cause.message}", cause)

internal fun poolConfig(handle: ConnectionHandle): HikariConfig =
    HikariConfig().apply {
        jdbcUrl = handle.jdbcUrl
        username = handle.username
        password = handle.password
        maximumPoolSize = handle.poolMax
        poolName = "charon-${handle.id}"
        // Pool default is autoCommit=true. The writer flips it
        // off per ingest for its single explicit transaction
        // (Stage 2.2); the reader flips it off so PG honours the
        // server-side cursor (JdbcAdbcReader) — each restores the
        // default before returning the connection to the pool.
        isAutoCommit = true
        // The same setting in the URL goes before this one.
        if (handle.jdbcUrl.startsWith("jdbc:postgresql:")) {
            addDataSourceProperty(DRIVER_LIMIT_NAME, DRIVER_LIMIT_BYTES.toString())
        }
    }

/**
 * Production provider — one lazily-built [HikariDataSource] per connection id.
 * Pools are keyed by id and built on first use; [close] disposes them all.
 */
class HikariConnectionProvider : DbConnectionProvider {
    private val pools = ConcurrentHashMap<String, HikariDataSource>()

    override fun open(handle: ConnectionHandle): Connection =
        pools
            .computeIfAbsent(handle.id) {
                HikariDataSource(poolConfig(handle))
            }.connection

    override fun close() {
        pools.values.forEach { runCatching { it.close() } }
        pools.clear()
    }
}
