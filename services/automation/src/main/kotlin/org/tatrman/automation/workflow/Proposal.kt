// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.ttr.metadata.model.RowSchemaColumn

/**
 * The values of a write that a person has to approve, as it would have been sent. Whoever approves them sends them in a
 * request of its own, so the key of this run is not among them.
 */
internal object Proposal {
    /** Each of [columns], null where the step gives nothing; it throws when a value does not fit its parameter. */
    fun of(
        columns: List<RowSchemaColumn>,
        given: Map<String, JsonElement>,
    ): JsonObject {
        val values = JsonObject(columns.associate { it.name to (given[it.name] ?: JsonNull) })
        val problems =
            RequestKey.problems(schema(columns), JsonObject(values.filterValues { it != JsonNull })) +
                columns.mapNotNull { tooLong(it, values.getValue(it.name)) }
        if (problems.isNotEmpty()) {
            throw ValueException(
                "the values do not fit the operation, and nobody can approve them so: ${problems.joinToString("; ")}",
                FailureCode.OWN,
            )
        }
        return values
    }

    private fun schema(columns: List<RowSchemaColumn>): JsonObject {
        val all = SingleRecipe.request(columns.associate { it.name to it.type })
        val properties = all.getValue("properties").jsonObject
        return JsonObject(
            all +
                mapOf(
                    "required" to JsonArray(columns.filterNot { it.optional }.map { JsonPrimitive(it.name) }),
                    "properties" to
                        JsonObject(
                            columns.associate { it.name to digits(it, properties.getValue(it.name).jsonObject) },
                        ),
                ),
        )
    }

    /** A decimal with the digits its column says; one that says none keeps the widest. */
    private fun digits(
        column: RowSchemaColumn,
        declared: JsonObject,
    ): JsonObject {
        val precision = column.length?.takeIf { "precision" in declared } ?: return declared
        val said = mapOf("precision" to JsonPrimitive(precision), "scale" to JsonPrimitive(column.precision ?: 0))
        return JsonObject(declared + said)
    }

    private fun tooLong(
        column: RowSchemaColumn,
        value: JsonElement,
    ): String? {
        val most = column.length ?: return null
        // A date and a time are written as texts too.
        val type = SingleRecipe.request(mapOf(column.name to column.type)).getValue("properties").jsonObject
        if (ValueType.of(type.getValue(column.name), floats = false) != ValueType.TEXT) return null
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return "${column.name} must have at most $most characters"
            .takeIf { text.codePointCount(0, text.length) > most }
    }
}
