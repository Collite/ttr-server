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

/** What the protocol kept of a decision, read back as the values it was made from. */
internal class RecordedDecision(
    private val name: String,
    private val recipe: RecipePiece,
    private val record: JsonObject,
    /** The rows of each part, of a decision that keeps them beside its record. */
    staged: Map<String, Table>? = null,
) {
    /** The rows of each part; null when they were not kept. */
    val inputs: Map<String, Table>? =
        staged ?: StepRecords.inputs(record)?.mapValues { (_, part) -> table(part as JsonObject) }

    /** The candidate that the decision was about; only a decision by a key has it. */
    val key: Map<String, BoundValue> by lazy {
        (record.getValue("key") as JsonObject).mapValues { (column, value) -> bound(column, value) }
    }

    fun ask(
        key: Map<String, BoundValue>,
        timeout: Duration,
    ) = DecisionAsk(
        name = name,
        fingerprint = text("fingerprint"),
        recipe = recipe,
        scope = null,
        path = "",
        modelFp = "",
        key = key,
        asOf = Instant.parse(text("asOf")),
        timeout = timeout,
    )

    /**
     * Whether it is the decision of the candidate [asked] for. A key is read as a request's is, in the types of its columns,
     * and compared as the decision itself finds its candidate ([CandidateKeys]): a time is the same with another offset,
     * and a text with the blanks that a column of a fixed width adds.
     */
    fun isOf(asked: JsonObject): Boolean {
        val kept = record.getValue("key") as JsonObject
        val request = SingleRecipe.request(recipe.keyTypes)
        return try {
            read(request, kept) == read(request, asked)
        } catch (_: ValueException) {
            false
        }
    }

    /** [asked] as the key of a candidate, read as [isOf] reads it; null when no candidate of the recipe can have it. */
    fun candidate(asked: JsonObject): Map<String, BoundValue>? {
        if (asked.keys != recipe.recipe.keyColumns.toSet()) return null
        val key =
            try {
                values(SingleRecipe.request(recipe.keyTypes), asked)
            } catch (_: ValueException) {
                return null
            }
        if (key.values.any { it == null }) return null
        return key.mapValues { (column, value) -> BoundValue(recipe.keyTypes[column] ?: "text", value) }
    }

    private fun read(
        request: JsonObject,
        key: JsonObject,
    ): Map<String, Any?> = values(request, key).mapValues { CandidateKeys.comparable(it.value) }

    private fun values(
        request: JsonObject,
        key: JsonObject,
    ): Map<String, Any?> {
        val declared = request.getValue("properties") as JsonObject
        return key.mapValues { (column, value) ->
            val type = ValueType.of(declared[column], floats = true)
            // No number for a text, nor the other way: the types below would read the one as the other.
            val text = (value as? JsonPrimitive)?.isString == true
            val texts = type in setOf(ValueType.TEXT, ValueType.DATE, ValueType.TIME)
            if (type != null && text != texts) throw ValueException("$column is of another type", FailureCode.OWN)
            (type ?: unknown(value)).bound(value)
        }
    }

    /** Of a column whose type is not known: as the value is written. */
    private fun unknown(value: JsonElement): ValueType =
        when {
            value !is JsonPrimitive || value.isString -> ValueType.TEXT
            value.booleanOrNull != null -> ValueType.BOOLEAN
            else -> ValueType.NUMBER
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
        val columns = columns(part)
        return Table(columns, (part.getValue("rows") as JsonArray).map { row(columns, it as JsonArray) })
    }

    companion object {
        /** The columns that [part] names. */
        fun columns(part: JsonObject): List<ManifestColumn> =
            (part.getValue("columns") as JsonArray).map {
                val column = it as JsonObject
                ManifestColumn(
                    (column.getValue("name") as JsonPrimitive).content,
                    (column.getValue("type") as JsonPrimitive).content,
                )
            }

        /** A row as it was recorded, each value in the type of its column. */
        fun row(
            columns: List<ManifestColumn>,
            row: JsonArray,
        ): List<Any?> = row.mapIndexed { i, value -> value(columns[i].type, value) }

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
            runCatching { OffsetDateTime.parse(text) }.getOrElse {
                LocalDateTime.parse(text).atOffset(ZoneOffset.UTC)
            }
    }
}
