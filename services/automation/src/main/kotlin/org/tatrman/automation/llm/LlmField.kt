// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import org.tatrman.automation.llm.LlmShape.Companion.UNKNOWN
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.ValueType
import org.tatrman.automation.workflow.Values

/** What a field of an answer can be. */
sealed interface LlmField {
    /** The schema it is asked for in; null where the compiler's is sent as it is. */
    val sent: JsonObject? get() = null

    /** [value] as the text that the field [name] holds; it throws [NoFit] when it is none. */
    fun read(
        name: String,
        value: JsonElement,
    ): String

    data object FreeText : LlmField {
        override fun read(
            name: String,
            value: JsonElement,
        ) = value.text() ?: throw NoFit("its field $name is no text")
    }

    /** An item of a closed list. One that is not in it is unknown, and so is none. */
    class ClosedItem(
        private val items: Set<String>,
    ) : LlmField {
        override fun read(
            name: String,
            value: JsonElement,
        ): String {
            if (value is JsonNull) return UNKNOWN
            val item = value.text() ?: throw NoFit("its field $name is no text")
            return if (item in items) item else UNKNOWN
        }
    }

    /**
     * One of several templates with its parameters: `{"template": …, "params": {…}}`. Beside the templates of the model
     * the answer can be the template `unknown`, and a parameter that the text does not give is null.
     */
    class Template(
        /** Of each template its parameters, in the order of the model, with the compiler's schema of each. */
        private val templates: Map<String, Map<String, JsonObject>>,
    ) : LlmField {
        /**
         * As a provider takes it that holds an answer to its schema: it knows neither `oneOf` nor `const`, and not each
         * knows `format`.
         */
        override val sent: JsonObject =
            JsonObject(
                mapOf(
                    "anyOf" to
                        JsonArray(
                            (templates - UNKNOWN + (UNKNOWN to emptyMap())).map { (template, params) ->
                                record(
                                    mapOf(
                                        TEMPLATE to
                                            buildJsonObject {
                                                put("type", "string")
                                                put("enum", JsonArray(listOf(JsonPrimitive(template))))
                                            },
                                        PARAMS to record(params.mapValues { orNull(it.value) }),
                                    ),
                                )
                            },
                        ),
                ),
            )

        /** The answer's own object, written by the service; the plain word where no template fits. */
        override fun read(
            name: String,
            value: JsonElement,
        ): String {
            if (value is JsonNull) return UNKNOWN
            val answer = (value as? JsonObject)?.takeIf { it.keys == setOf(TEMPLATE, PARAMS) }
            val template = answer?.get(TEMPLATE)?.text()
            val given = answer?.get(PARAMS) as? JsonObject
            if (template == null || given == null) throw NoFit("its field $name is no template with its parameters")
            val params = templates[template]?.takeIf { template != UNKNOWN } ?: return UNKNOWN
            // The name of a parameter that nobody asked for is the model's own text.
            if (given.keys != params.keys) {
                throw NoFit("its field $name has not just the parameters of the template $template")
            }
            return JsonObject(
                mapOf(
                    TEMPLATE to JsonPrimitive(template),
                    PARAMS to
                        JsonObject(
                            params.mapValues { (param, schema) ->
                                parameter(schema, given.getValue(param))
                                    ?: throw NoFit(
                                        "its field $name has a parameter $param of the template $template that is no " +
                                            type(schema),
                                    )
                            },
                        ),
                ),
            ).toString()
        }

        /** [value] as the protocol writes one of its type; null when it is none. */
        private fun parameter(
            schema: JsonObject,
            value: JsonElement,
        ): JsonElement? {
            if (value is JsonNull) return value
            val type = ValueType.of(schema, floats = false) ?: return null
            // No number for a text, nor the other way.
            val texts = type in setOf(ValueType.TEXT, ValueType.DATE, ValueType.TIME)
            if (value !is JsonPrimitive || value.isString != texts) return null
            (schema["enum"] as? JsonArray)?.let { items ->
                return if (value in items) value else JsonPrimitive(UNKNOWN)
            }
            return try {
                Values.json(type.bound(value))
            } catch (_: ValueException) {
                null
            }
        }

        private fun type(schema: JsonObject): String {
            val type = schema["type"]
            val one = if (type is JsonArray) type.singleOrNull { it != JsonPrimitive("null") } else type
            return (schema["format"] ?: one)?.text() ?: "value of its type"
        }

        companion object {
            private const val TEMPLATE = "template"
            private const val PARAMS = "params"

            /** The templates that the compiler's [schema] of a field lists; null when it is not of that form. */
            fun of(schema: JsonObject): Template? {
                val branches = schema["oneOf"] as? JsonArray ?: return null
                val templates =
                    branches.associate { branch ->
                        val fields = branch.properties()
                        val name = (fields?.get(TEMPLATE) as? JsonObject)?.get("const")?.text() ?: return null
                        val params = fields[PARAMS]?.properties() ?: return null
                        name to params.mapValues { (_, of) -> (of as? JsonObject) ?: return null }
                    }
                val known = templates.values.flatMap { it.values }.all { ValueType.of(it, floats = false) != null }
                return if (known) Template(templates) else null
            }

            /** The name of the template that [text] was read as, without its parameters. */
            fun nameOf(text: String): String =
                if (text == UNKNOWN) {
                    text
                } else {
                    checkNotNull((Json.parseToJsonElement(text) as JsonObject).getValue(TEMPLATE).text())
                }

            private fun JsonElement.properties() = (this as? JsonObject)?.get("properties") as? JsonObject

            private fun record(fields: Map<String, JsonObject>) =
                buildJsonObject {
                    put("type", "object")
                    put("additionalProperties", false)
                    put("required", JsonArray(fields.keys.map(::JsonPrimitive)))
                    put("properties", JsonObject(fields))
                }

            /** [schema] with a null beside its type. One that has it already stays as it is. */
            private fun orNull(schema: JsonObject): JsonObject {
                val none = JsonPrimitive("null")
                val types = schema["type"] as? JsonArray ?: listOfNotNull(schema["type"])
                val items = schema["enum"] as? JsonArray
                return JsonObject(
                    schema - "format" + ("type" to JsonArray((types + none).distinct())) +
                        listOfNotNull(items?.let { "enum" to JsonArray((it + JsonNull).distinct()) }),
                )
            }
        }
    }
}

private fun JsonElement.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
