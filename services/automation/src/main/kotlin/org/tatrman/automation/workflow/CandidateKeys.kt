// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Table
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Which rows of a recipe's candidates, or of its decision, are about which candidate. */
internal object CandidateKeys {
    /** The rows of the candidate [asked] for; all of them when none is. */
    fun narrowed(
        table: Table,
        asked: Map<String, BoundValue>?,
    ): Table {
        if (asked == null) return table
        val names = asked.keys.toList()
        val key = names.map { comparable(asked.getValue(it).value) }
        return table.copy(rows = keysOf(table, names).zip(table.rows).filter { it.first == key }.map { it.second })
    }

    /** Of every row the values of its key, as they compare. */
    fun keysOf(
        table: Table,
        names: List<String>,
    ): List<List<Any?>> {
        val at = names.map { name -> table.columns.indexOfFirst { it.name == name } }
        if (at.any { it < 0 }) {
            throw ValueException(
                "a candidate is known by ${names.sorted()}, and there is no such column",
                FailureCode.OWN,
            )
        }
        return table.rows.map { row -> at.map { comparable(row[it]) } }
    }

    /** One value for all the ways a database, a request and a step write it. A column of a fixed width pads its texts. */
    fun comparable(value: Any?): Any? =
        when (value) {
            is Double -> if (value.isFinite()) BigDecimal(value.toString()).stripTrailingZeros() else value
            is Number -> BigDecimal(value.toString()).stripTrailingZeros()
            is OffsetDateTime -> value.toInstant()
            is LocalDateTime -> value.toInstant(ZoneOffset.UTC)
            is LocalDate -> value.atStartOfDay().toInstant(ZoneOffset.UTC)
            is Instant -> value
            is String -> value.trimEnd(' ')
            else -> value
        }
}
