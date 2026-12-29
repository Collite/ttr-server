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

/** Rows that belong to no candidate of a decision. */
internal class Strays(
    val otherKey: Int,
    val noKey: Int,
)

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
        val at = places(table, names)
        return table.rows.map { row -> at.map { comparable(row[it]) } }
    }

    /**
     * The rows of [table] about one of [candidates], each with its candidate's own key, in value and in type. A statement
     * compares more strictly than [comparable] does: it would not find the row for the blanks at the end of a text, or for
     * a number that a column of another type rounds.
     */
    fun about(
        candidates: Table,
        table: Table,
        names: List<String>,
    ): Table {
        val from = places(candidates, names)
        val own = keysOf(candidates, names).zip(candidates.rows).toMap()
        val to = places(table, names)
        return Table(
            table.columns.mapIndexed { i, column ->
                if (i in to) column.copy(type = candidates.columns[from[to.indexOf(i)]].type) else column
            },
            keysOf(table, names).zip(table.rows).mapNotNull { (key, row) ->
                own[key]?.let { candidate ->
                    row.mapIndexed { i, value -> if (i in to) candidate[from[to.indexOf(i)]] else value }
                }
            },
        )
    }

    /** How many rows of [table] are about none of [candidates]: those with another key, and those without one. */
    fun strays(
        candidates: Table,
        table: Table,
        names: List<String>,
    ): Strays {
        val known = keysOf(candidates, names).toSet()
        val others = keysOf(table, names).filter { it !in known }
        val without = others.count { null in it }
        return Strays(others.size - without, without)
    }

    private fun places(
        table: Table,
        names: List<String>,
    ): List<Int> {
        val at = names.map { name -> table.columns.indexOfFirst { it.name == name } }
        if (at.any { it < 0 }) {
            throw ValueException(
                "a candidate is known by ${names.sorted()}, and there is no such column",
                FailureCode.OWN,
            )
        }
        return at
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
