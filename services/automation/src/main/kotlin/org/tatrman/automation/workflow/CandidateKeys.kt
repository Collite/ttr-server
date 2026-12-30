// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Table
import org.tatrman.automation.runner.unpadded
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

/** Rows that belong to no candidate of a decision. */
internal class Strays(
    val otherKey: Int,
    val noKey: Int,
) {
    companion object {
        val NONE = Strays(0, 0)
    }

    val any: Boolean get() = otherKey + noKey > 0

    /** As a record has them; it says nothing of what there is none of. */
    fun counts(): Map<String, JsonElement> =
        mapOf("withoutCandidate" to otherKey, "withoutKey" to noKey)
            .filterValues { it > 0 }
            .mapValues { JsonPrimitive(it.value) }

    /** The source took a key for the one [asked] for, and the decision would not. No key is named. */
    fun failure(
        recipe: String,
        asked: String,
        source: String,
    ) = ValueException(
        "the recipe $recipe asked for the $asked of one candidate, and its $source gave $otherKey rows with another " +
            "key and $noKey without one",
        FailureCode.OWN,
    )
}

/** What is wrong with the rows that a decision answered, beside the candidates it was made about. */
internal class Misfits(
    private val withoutKey: Int,
    private val withoutCandidate: Int,
    private val repeated: Int,
    private val unanswered: Int,
) {
    val any: Boolean get() = withoutKey + withoutCandidate + repeated + unanswered > 0

    /** As the record has them, all four: a decision without any says nothing of them. */
    fun counts() =
        JsonObject(
            mapOf(
                "withoutKey" to withoutKey,
                "withoutCandidate" to withoutCandidate,
                "candidatesRepeated" to repeated,
                "candidatesUnanswered" to unanswered,
            ).mapValues { JsonPrimitive(it.value) },
        )

    /** The statement would answer the same again. No key is named. */
    fun failure(recipe: String) =
        ValueException(
            "the decision of the recipe $recipe does not fit its candidates: $withoutKey rows without a key, " +
                "$withoutCandidate rows about no candidate, $repeated candidates with too many rows and " +
                "$unanswered without any",
            FailureCode.OWN,
        )
}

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
        val at = places(table, names)
        var other = 0
        var without = 0
        // Row by row: of a large read not all keys are held at once.
        for (row in table.rows) {
            val key = at.map { comparable(row[it]) }
            if (key in known) continue
            if (null in key) without++ else other++
        }
        return Strays(other, without)
    }

    /**
     * Holds the rows of [answer] against all [candidates]: no row is about anything else, and each candidate has its row.
     * With [once] it has no more than one, and when that is null nobody knows how many it is to have. Two candidates with
     * one key have one each: when one key is asked for, only its candidate has to be single, and the others are answered
     * as they are.
     */
    fun misfits(
        candidates: Table,
        answer: Table,
        names: List<String>,
        once: Boolean?,
    ): Misfits {
        val rows = HashMap<List<Any?>, Fit>()
        val from = places(candidates, names)
        // Row by row, as in [strays]: only the keys of the candidates are held.
        for (row in candidates.rows) rows.getOrPut(from.map { comparable(row[it]) }, ::Fit).candidates++
        val to = places(answer, names)
        var other = 0
        var without = 0
        for (row in answer.rows) {
            val key = to.map { comparable(row[it]) }
            val fit = rows[key]
            when {
                fit != null -> fit.rows++
                null in key -> without++
                else -> other++
            }
        }
        return Misfits(
            withoutKey = without,
            withoutCandidate = other,
            repeated = if (once == true) rows.values.count { it.rows > it.candidates } else 0,
            unanswered = if (once != null) rows.values.count { it.rows < it.candidates } else 0,
        )
    }

    private class Fit {
        var candidates = 0
        var rows = 0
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

    /**
     * One value for all the ways a database, a request and a step write it. A column of a fixed width pads its texts, and
     * the database of a decision keeps no time finer than a microsecond, though a source may give one.
     */
    fun comparable(value: Any?): Any? =
        when (value) {
            is Double -> if (value.isFinite()) BigDecimal(value.toString()).stripTrailingZeros() else value
            is Number -> BigDecimal(value.toString()).stripTrailingZeros()
            is OffsetDateTime -> inMicros(value.toInstant())
            is LocalDateTime -> inMicros(value.toInstant(ZoneOffset.UTC))
            is LocalDate -> value.atStartOfDay().toInstant(ZoneOffset.UTC)
            is Instant -> inMicros(value)
            is String -> unpadded(value)
            else -> value
        }

    /** Cut toward 1970, as the driver of that database cuts a time that it is given. */
    private fun inMicros(time: Instant): Instant {
        val earlier = time.truncatedTo(ChronoUnit.MICROS)
        return if (time < Instant.EPOCH && earlier < time) earlier.plus(1, ChronoUnit.MICROS) else earlier
    }
}
