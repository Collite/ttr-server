// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.tatrman.automation.bundle.ManifestColumn
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.runner.Table
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** What the protocol kept of the decision of one candidate, read back as the values it was made from. */
internal class RecordedDecision(
    private val name: String,
    private val recipe: RecipePiece,
    private val record: JsonObject,
) {
    /** The rows of each part; null when they were not kept. */
    val inputs: Map<String, Table>? =
        (record["inputs"] as? JsonObject)?.takeUnless { it["notKept"] is JsonPrimitive }?.mapValues { (_, part) ->
            table(part as JsonObject)
        }

    fun ask(timeout: Duration) =
        DecisionAsk(
            name = name,
            fingerprint = text("fingerprint"),
            recipe = recipe,
            scope = null,
            path = "",
            modelFp = "",
            key = (record.getValue("key") as JsonObject).mapValues { (column, value) -> bound(column, value) },
            asOf = Instant.parse(text("asOf")),
            timeout = timeout,
        )

    /**
     * Whether it is the decision of the candidate [asked] for. A key is read as a request's is, in the types of its columns,
     * and compared by value: the record has a time in UTC, however the request wrote it.
     */
    fun isOf(asked: JsonObject): Boolean {
        val kept = record.getValue("key") as JsonObject
        if (RunRequest.canonical(kept) == RunRequest.canonical(asked)) return true
        val request = SingleRecipe.request(recipe.keyTypes)
        // The digits a request of the recipe may have are no matter here: a workflow's own may have more.
        if (RequestKey.resultProblems(request, asked).isNotEmpty()) return false
        return try {
            read(request, kept) == read(request, asked)
        } catch (_: ValueException) {
            false
        }
    }

    private fun read(
        request: JsonObject,
        key: JsonObject,
    ): Map<String, Any?> {
        val declared = request.getValue("properties") as JsonObject
        return key.mapValues { (column, value) ->
            CandidateKeys.comparable(ValueType.of(declared[column], floats = true)?.bound(value))
        }
    }

    private fun text(field: String): String = (record.getValue(field) as JsonPrimitive).content

    private fun bound(
        column: String,
        value: JsonElement,
    ): BoundValue {
        // A column the candidates do not name is taken as it is written.
        val type =
            recipe.keyTypes[column] ?: when {
                value !is JsonPrimitive || value.isString -> "text"
                value.booleanOrNull != null -> "bool"
                else -> "decimal"
            }
        return BoundValue(type, value(type, value))
    }

    private fun table(part: JsonObject): Table {
        val columns =
            (part.getValue("columns") as JsonArray).map {
                val column = it as JsonObject
                ManifestColumn(
                    (column.getValue("name") as JsonPrimitive).content,
                    (column.getValue("type") as JsonPrimitive).content,
                )
            }
        val rows =
            (part.getValue("rows") as JsonArray).map { row ->
                (row as JsonArray).mapIndexed { i, value -> value(columns[i].type, value) }
            }
        return Table(columns, rows)
    }

    private fun value(
        type: String,
        value: JsonElement,
    ): Any? {
        if (value == JsonNull) return null
        val text = checkNotNull((value as JsonPrimitive).contentOrNull)
        return when (type.lowercase()) {
            "int", "integer", "bigint" -> text.toBigDecimal().longValueExact()
            "decimal", "numeric" -> text.toBigDecimal()
            // Also the words for the two infinities and for what is no number.
            "float", "double", "real" -> text.toDouble()
            "bool", "boolean" -> checkNotNull(value.booleanOrNull)
            "date" -> LocalDate.parse(text)
            "timestamp", "datetime" -> time(text).toLocalDateTime()
            "timestamptz" -> time(text)
            else -> text
        }
    }

    /** The record has every time in UTC; one of a column without a zone may be written without one. */
    private fun time(text: String): OffsetDateTime =
        runCatching { OffsetDateTime.parse(text) }.getOrElse { LocalDateTime.parse(text).atOffset(ZoneOffset.UTC) }
}
