// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.dispatch

import org.tatrman.docwh.pipeline.clients.GatewayException
import org.tatrman.docwh.pipeline.clients.StoreException
import java.io.IOException
import java.sql.SQLException
import java.sql.SQLTransientException

/**
 * Whether [e] is an infrastructure failure, worth another delivery (docproc's `failures.py`):
 * a [StoreException.transient] or [GatewayException.transient] answer, the transport (an [IOException]), or PostgreSQL's
 * operational failures — a [SQLTransientException], or an SQLSTATE of the classes psycopg 3 raises as
 * `OperationalError`, which docproc retries: 08 connection, 40 transaction rollback (serialization,
 * deadlock), 53 insufficient resources, 55 object not in prerequisite state (lock not available), 57 operator
 * intervention (`57P01` admin shutdown, `57P03` cannot connect now — a database restart), 58 system error. PgJDBC
 * raises all of them as a plain `PSQLException`, so the class decides. The first of these in the cause chain decides;
 * anything else is the input's answer (or a bug). The one rule of the hosted worker and the completion consumer, both
 * bounded by `docwh.pipeline.max-deliveries`.
 */
fun isTransient(e: Throwable): Boolean {
    for (c in generateSequence(e) { it.cause }.take(MAX_CAUSES)) {
        when (c) {
            is StoreException -> return c.transient
            is GatewayException -> return c.transient
            is IOException, is SQLTransientException -> return true
            is SQLException -> if (c.sqlState?.take(2) in OPERATIONAL_CLASSES) return true
        }
    }
    return false
}

/** The SQLSTATE classes psycopg 3 maps to `OperationalError` (`psycopg.errors`), docproc's transient database rule. */
private val OPERATIONAL_CLASSES = setOf("08", "40", "53", "55", "57", "58")

/** The infrastructure-redelivery bound (`max_deliveries`), as docproc's `config.py`. */
const val DEFAULT_MAX_DELIVERIES = 10

private const val MAX_CAUSES = 8
