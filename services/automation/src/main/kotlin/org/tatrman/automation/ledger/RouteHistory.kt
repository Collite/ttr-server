// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import kotlinx.serialization.json.JsonObject
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import java.util.UUID

/** Called only under the run row lock in the evaluation transaction. */
internal fun insertRouteHistory(
    run: UUID,
    routes: Map<String, List<JsonObject>>,
) {
    for ((name, rows) in routes) {
        RunRouteRows.batchInsert(rows.withIndex().asSequence(), shouldReturnGeneratedValues = false) { (ordinal, row) ->
            this[RunRouteRows.run] = run
            this[RunRouteRows.route] = name
            this[RunRouteRows.ordinal] = ordinal
            this[RunRouteRows.payload] = row.toString()
        }
    }
}

internal fun checkRouteHistory(
    run: UUID,
    routes: Map<String, List<JsonObject>>,
) {
    for ((name, rows) in routes) {
        val actual =
            RunRouteRows
                .select(RunRouteRows.ordinal, RunRouteRows.payload)
                .where { (RunRouteRows.run eq run) and (RunRouteRows.route eq name) }
                .orderBy(RunRouteRows.ordinal, SortOrder.ASC)
        var count = 0
        for (row in actual) {
            val ordinal = row[RunRouteRows.ordinal]
            check(ordinal == count && row[RunRouteRows.payload] == rows.getOrNull(ordinal)?.toString()) {
                "a pinned run's route evidence cannot change"
            }
            count++
        }
        check(count == rows.size) { "a pinned run's route evidence cannot change" }
    }
}

internal data class HistoricalRoutePage(
    val rows: List<JsonObject>,
    val rowCount: Long,
)
