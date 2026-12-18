// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.api.scalar

/**
 * The route reader and capture project the same columns from the published Arrow rows: every column the compiled
 * route selects, in its order — the recipe's key, the columns an action's wiring names (an address, a customer)
 * and `verdict_reason`. A name the output repeats keeps its first column, as the key lookup always did.
 */
internal class RouteProjection(
    keys: List<String>,
    table: Table,
) {
    private val columns: Map<String, Int> =
        LinkedHashMap<String, Int>().apply {
            table.columns.forEachIndexed { index, column -> putIfAbsent(column.name, index) }
        }

    init {
        val missing = (keys + "verdict_reason").filterNot { it in columns }
        require(missing.isEmpty()) { "route output lacks ${missing.joinToString()}" }
    }

    fun row(values: List<Any?>): JsonObject = JsonObject(columns.mapValues { (_, index) -> scalar(values[index]) })
}
