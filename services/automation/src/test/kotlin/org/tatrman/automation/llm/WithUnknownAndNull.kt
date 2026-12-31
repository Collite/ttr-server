// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** The same schema or manifest from a compiler that writes the template `unknown`, and null for each parameter, itself. */
internal fun JsonElement.withUnknownAndNull(): JsonElement =
    when (this) {
        is JsonObject ->
            JsonObject(
                mapValues { (name, value) ->
                    if (name == "oneOf") {
                        JsonArray(value.jsonArray.map(::orNull) + UNKNOWN)
                    } else {
                        value.withUnknownAndNull()
                    }
                },
            )
        is JsonArray -> JsonArray(map { it.withUnknownAndNull() })
        else -> this
    }

/** The same schema or manifest from a compiler before 0.23.4, which writes neither for a template. */
internal fun JsonElement.withoutUnknownAndNull(): JsonElement =
    when (this) {
        is JsonObject ->
            JsonObject(
                mapValues { (name, value) ->
                    if (name == "oneOf") {
                        JsonArray((value.jsonArray - UNKNOWN).map(::notNull))
                    } else {
                        value.withoutUnknownAndNull()
                    }
                },
            )
        is JsonArray -> JsonArray(map { it.withoutUnknownAndNull() })
        else -> this
    }

private val UNKNOWN =
    Json.parseToJsonElement(
        """{"type": "object", "additionalProperties": false, "required": ["template", "params"], "properties": {
            "template": {"const": "unknown"},
            "params": {"type": "object", "additionalProperties": false, "required": [], "properties": {}}}}""",
    )

private fun orNull(template: JsonElement): JsonElement =
    parameters(template) { one ->
        one + ("type" to JsonArray(listOf(one.getValue("type"), JsonPrimitive("null")))) +
            listOfNotNull((one["enum"] as? JsonArray)?.let { "enum" to JsonArray(it + JsonNull) })
    }

private fun notNull(template: JsonElement): JsonElement =
    parameters(template) { one -> one + ("type" to one.getValue("type").jsonArray.first()) }

private fun parameters(
    template: JsonElement,
    change: (JsonObject) -> Map<String, JsonElement>,
): JsonElement =
    template.jsonObject.with("properties") { properties ->
        properties.with("params") { params ->
            params.with("properties") { all -> JsonObject(all.mapValues { JsonObject(change(it.value.jsonObject)) }) }
        }
    }

private fun JsonObject.with(
    name: String,
    change: (JsonObject) -> JsonObject,
) = JsonObject(this + (name to change(getValue(name).jsonObject)))
