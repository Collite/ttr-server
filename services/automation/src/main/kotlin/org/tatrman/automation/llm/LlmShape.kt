// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The answer is not what was asked for. The [message] says how, without a word of the answer. */
class NoFit(
    message: String,
) : Exception(message)

/** What a call answers: one record, or as many as it finds in the text. */
class LlmShape(
    /** The items of each field that is an item of a closed list; null for a free text. */
    private val fields: Map<String, Set<String>?>,
    private val rows: Boolean,
    /** The compiler's schema of the answer. */
    private val schema: JsonObject,
) {
    /**
     * The schema as it is sent. A provider that holds an answer to its schema takes only an object at the root, so an
     * array travels inside one.
     */
    val sent: JsonObject =
        if (!rows) {
            schema
        } else {
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", JsonArray(listOf(JsonPrimitive(ROWS))))
                put("properties", JsonObject(mapOf(ROWS to schema)))
            }
        }

    /** The records of an answer, by field. Whatever the gateway has checked is checked here. */
    fun read(content: String): List<Map<String, String>> {
        val root =
            try {
                Json.parseToJsonElement(content)
            } catch (_: IllegalArgumentException) {
                // The parser's own message repeats the text.
                null
            }
        // The parser takes a bare word for a value.
        if (root !is JsonObject) throw NoFit("it is no JSON object")
        if (!rows) return listOf(record(root)).also { once(content, fields.size) }
        val list = root.takeIf { it.keys == setOf(ROWS) }?.get(ROWS) as? JsonArray
        if (list == null) throw NoFit("it is no object with the list $ROWS alone")
        // The text that was asked about would be missing from what is decided, and nobody would see it.
        if (list.isEmpty()) throw NoFit("its list $ROWS is empty")
        return list.map(::record).also { once(content, 1 + list.size * fields.size) }
    }

    /**
     * The parser takes a field that stands twice and keeps the last, without a word. The records are flat and have
     * every field, so an answer has [names] names, and as many colons outside its texts.
     */
    private fun once(
        content: String,
        names: Int,
    ) {
        var colons = 0
        var text = false
        var at = 0
        while (at < content.length) {
            when (content[at]) {
                '"' -> text = !text
                '\\' -> at++
                ':' -> if (!text) colons++
            }
            at++
        }
        if (colons != names) throw NoFit("a field stands twice in it")
    }

    private fun record(element: JsonElement): Map<String, String> {
        val record = element as? JsonObject ?: throw NoFit("a record of it is no object")
        (fields.keys - record.keys).firstOrNull()?.let { throw NoFit("it has no field $it") }
        // The name of a field that nobody asked for is the model's own text.
        if (record.size > fields.size) throw NoFit("it has a field that was not asked for")
        return fields.mapValues { (name, items) -> value(name, items, record.getValue(name)) }
    }

    private fun value(
        name: String,
        items: Set<String>?,
        value: JsonElement,
    ): String {
        if (items != null && value is JsonNull) return UNKNOWN
        val text =
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw NoFit("its field $name is no text")
        return if (items == null || text in items) text else UNKNOWN
    }

    companion object {
        const val UNKNOWN = "unknown"
        private const val ROWS = "rows"
    }
}
