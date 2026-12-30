// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import java.util.concurrent.CopyOnWriteArrayList

/**
 * A door for specs that decide: it holds the rows of a recipe's parts, by the columns a part is read with. A read by a key
 * gets the rows of that key, as the database behind the real door would give them.
 */
class PartsDoor(
    vararg val rows: Pair<List<String>, List<List<Any?>>>,
) : Door {
    val asked = CopyOnWriteArrayList<DoorRead>()

    /** Runs for each read, before it is answered. */
    @Volatile
    var onRead: suspend (DoorRead) -> Unit = {}

    @Volatile
    var warnings: Set<String> = emptySet()

    /** The reads that [warnings] are said of. */
    @Volatile
    var warned: (DoorRead) -> Boolean = { true }

    /** The rows that a call of a query gets; null when no query is expected. */
    @Volatile
    var answers: ((DoorQuery) -> Table)? = null

    override suspend fun query(query: DoorQuery): QueryAnswer {
        val rows = checkNotNull(answers) { "this door answers no query" }(query)
        return QueryAnswer(rows, truncated = false, warnings = emptySet(), world = query.world)
    }

    override suspend fun read(read: DoorRead): ReadResult {
        asked += read
        onRead(read)
        val names = read.columns.map { it.name }
        val all = checkNotNull(rows.toMap()[names]) { "this door has no rows with the columns $names" }
        val by = KEYED.find(read.sql)?.groupValues?.get(1)
        val found = if (by == null) all else all.filter { it[names.indexOf(by)] == read.bindings.getValue(KEY).value }
        found.forEach { read.held?.add(it) }
        return ReadResult(Table(read.columns, found), if (warned(read)) warnings else emptySet())
    }

    private companion object {
        const val KEY = "_au_port_0_0"
        val KEYED = Regex("AS _au_candidates WHERE \"(\\w+)\" IN \\(:$KEY\\)$")
    }
}
