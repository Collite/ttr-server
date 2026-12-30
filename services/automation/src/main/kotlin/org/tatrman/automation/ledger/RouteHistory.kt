// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import kotlinx.serialization.json.JsonObject

internal data class HistoricalRoutePage(
    val rows: List<JsonObject>,
    val rowCount: Long,
)
