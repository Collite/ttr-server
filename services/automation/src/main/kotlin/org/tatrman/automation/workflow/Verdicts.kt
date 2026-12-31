// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.HexFormat

/** Why a candidate got no route, and what it is about: tables, inputs or bindings. */
data class Refusal(
    val reason: String,
    val names: List<String>,
) {
    fun json(): JsonObject =
        buildJsonObject {
            put("reason", reason)
            put("names", JsonArray(names.map(::JsonPrimitive)))
        }
}

/** One row of a decision. A candidate has more than one only where every row of the table that matches counts. */
data class VerdictRow(
    /** The key's columns. */
    val candidate: JsonObject,
    /** 0, 1, … among the rows of the candidate. */
    val ordinal: Int,
    val route: String?,
    val because: String?,
    val values: JsonObject,
    val refused: Refusal? = null,
    /** What an LLM took the candidate's texts for; null when the recipe asks none. */
    val remarks: List<Remark>? = null,
) {
    /** One text per candidate, whatever its numbers are written as. */
    val hash: String by lazy {
        HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(RunRequest.canonical(candidate).toByteArray()),
        )
    }
}

/** What a `decide` came to. */
data class Verdicts(
    val recipe: String,
    val rows: List<VerdictRow>,
    /** Whether the ledger's rows have the values; false where the model's own table is the place for them. */
    val withValues: Boolean = true,
) {
    /** The one verdict there is, by these [names]. */
    fun only(names: Set<String>): JsonObject {
        val row =
            rows.singleOrNull()
                ?: throw ValueException(
                    "the recipe $recipe gave ${rows.size} verdicts where one is meant",
                    FailureCode.OWN,
                )
        val all =
            row.candidate + row.values + mapOf("route" to Values.json(row.route), "because" to Values.json(row.because))
        return JsonObject(
            names.associateWith {
                all[it] ?: throw ValueException(
                    "the recipe $recipe answers no $it",
                    FailureCode.OWN,
                )
            },
        )
    }

    private val byCandidate = rows.groupBy { it.hash }.values
    private val refused = byCandidate.map { it.first() }.filter { it.refused != null }

    val candidates: Int get() = byCandidate.size
    val allRefused: Boolean get() = refused.isNotEmpty() && refused.size == candidates

    /** `no_row (block_state)`, once per reason and names. */
    val reasons: String
        get() =
            refused.mapNotNull { it.refused }.distinct().joinToString(
                "; ",
            ) { "${it.reason} (${it.names.joinToString()})" }

    /** How many verdicts each route has, and how many candidates each reason. */
    fun counts(): JsonObject =
        buildJsonObject {
            put("candidates", candidates)
            put("routes", count(routed().map { checkNotNull(it.route) }))
            put("refused", count(refused.map { checkNotNull(it.refused).reason }))
        }

    /** For the run's result: `decisions` and `refused`, by candidate up to [LISTED] of them and above as counts. */
    fun summary(): JsonObject =
        JsonObject(
            if (candidates <= LISTED) {
                mapOf(DECISIONS to JsonArray(routed().map(::decision)), REFUSED to JsonArray(refused.map(::refusal)))
            } else {
                val counts = counts()
                mapOf(
                    DECISIONS to counted("routes", counts, routed().distinctBy { it.hash }.size),
                    REFUSED to
                        counted("reasons", JsonObject(mapOf("reasons" to counts.getValue("refused"))), refused.size),
                )
            },
        )

    private fun routed() = rows.filter { it.route != null }

    private fun decision(row: VerdictRow): JsonObject =
        buildJsonObject {
            put("recipe", recipe)
            put("candidate", row.candidate)
            put("route", row.route)
            put("because", row.because)
            put("values", row.values)
            row.remarks?.let { all -> put("remarks", JsonArray(all.map { it.json() })) }
        }

    private fun refusal(row: VerdictRow): JsonObject =
        JsonObject(mapOf<String, JsonElement>("candidate" to row.candidate) + checkNotNull(row.refused).json())

    private fun counted(
        name: String,
        counts: JsonObject,
        candidates: Int,
    ): JsonArray {
        if (candidates == 0) return JsonArray(emptyList())
        return JsonArray(
            listOf(
                buildJsonObject {
                    put("recipe", recipe)
                    put("candidates", candidates)
                    put(name, counts.getValue(name))
                },
            ),
        )
    }

    private fun count(of: List<String>): JsonObject =
        JsonObject(of.groupingBy { it }.eachCount().mapValues { JsonPrimitive(it.value) })

    companion object {
        const val DECISIONS = "decisions"
        const val REFUSED = "refused"

        /** The candidates a result names one by one. */
        const val LISTED = 500
    }
}
