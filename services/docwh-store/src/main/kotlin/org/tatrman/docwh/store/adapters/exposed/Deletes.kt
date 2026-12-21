// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager

/**
 * A withdrawal's statement in the caller's transaction: [sql] with its leading text parameters [leading], then
 * one `bigint[]` parameter for `= ANY(?)`, so a document of any size is one statement. Answers the rows it changed.
 */
internal fun updateByIds(
    sql: String,
    ids: Collection<Long>,
    vararg leading: String,
): Int {
    if (ids.isEmpty()) return 0
    val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
    return jdbc.prepareStatement(sql).use { ps ->
        leading.forEachIndexed { i, v -> ps.setString(i + 1, v) }
        ps.setArray(leading.size + 1, jdbc.createArrayOf("bigint", ids.distinct().toTypedArray()))
        ps.executeUpdate()
    }
}

/** The ids [sql] (one `bigint[]` parameter for `= ANY(?)`) selects in its first column. */
internal fun idsByIds(
    sql: String,
    ids: Collection<Long>,
): Set<Long> {
    if (ids.isEmpty()) return emptySet()
    val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
    return jdbc.prepareStatement(sql).use { ps ->
        ps.setArray(1, jdbc.createArrayOf("bigint", ids.distinct().toTypedArray()))
        ps.executeQuery().use { rs ->
            val out = LinkedHashSet<Long>()
            while (rs.next()) out += rs.getLong(1)
            out
        }
    }
}
