// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.api.scalar

/** The route reader and capture project the same columns from the published Arrow rows. */
internal class RouteProjection(
    keys: List<String>,
    table: Table,
) {
    private val columns =
        (keys + "verdict_reason").associateWith { name -> table.columns.indexOfFirst { it.name == name } }

    fun row(values: List<Any?>): JsonObject = JsonObject(columns.mapValues { (_, index) -> scalar(values[index]) })
}
