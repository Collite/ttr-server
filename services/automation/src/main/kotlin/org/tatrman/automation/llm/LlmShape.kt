// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.bundle.Fingerprints

/** The answer is not what was asked for. The [message] says how, without a word of the answer. */
class NoFit(
    message: String,
) : Exception(message)

/** What a call answers: one record, or as many as it finds in the text. */
class LlmShape(
    private val fields: Map<String, LlmField>,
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
            record(schema)
        } else {
            val list =
                JsonObject(
                    schema + listOfNotNull((schema["items"] as? JsonObject)?.let { "items" to record(it) }),
                )
            buildJsonObject {
                put("type", "object")
                put("additionalProperties", false)
                put("required", JsonArray(listOf(JsonPrimitive(ROWS))))
                put("properties", JsonObject(mapOf(ROWS to list)))
            }
        }

    /**
     * The sum of [sent] as it goes out, which a record keeps: the approval of a call does not cover the form in which
     * it is asked. It says nothing of the prompt or the model.
     */
    val form: String by lazy { Fingerprints.sha256(sent.toString()) }

    /** The compiler's schema of one record, with the fields that are asked for in another form than its own. */
    private fun record(schema: JsonObject): JsonObject {
        val own = fields.mapNotNull { (name, field) -> field.sent?.let { name to it } }
        val properties = schema["properties"] as? JsonObject
        if (own.isEmpty() || properties == null) return schema
        return JsonObject(schema + ("properties" to JsonObject(properties + own)))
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
        val records =
            if (!rows) {
                listOf(read(root))
            } else {
                val list = root.takeIf { it.keys == setOf(ROWS) }?.get(ROWS) as? JsonArray
                if (list == null) throw NoFit("it is no object with the list $ROWS alone")
                // The text that was asked about would be missing from what is decided, and nobody would see it.
                if (list.isEmpty()) throw NoFit("its list $ROWS is empty")
                list.map(::read)
            }
        // The parser takes a field that stands twice and keeps the last, without a word.
        if (colons(content) != names(root)) throw NoFit("a field stands twice in it")
        return records
    }

    /** The colons outside the texts of [content]: as many as it has names. */
    private fun colons(content: String): Int {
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
        return colons
    }

    private fun names(element: JsonElement): Int =
        when (element) {
            is JsonObject -> element.size + element.values.sumOf(::names)
            is JsonArray -> element.sumOf(::names)
            else -> 0
        }

    private fun read(element: JsonElement): Map<String, String> {
        val record = element as? JsonObject ?: throw NoFit("a record of it is no object")
        (fields.keys - record.keys).firstOrNull()?.let { throw NoFit("it has no field $it") }
        // The name of a field that nobody asked for is the model's own text.
        if (record.size > fields.size) throw NoFit("it has a field that was not asked for")
        return fields.mapValues { (name, field) -> field.read(name, record.getValue(name)) }
    }

    companion object {
        const val UNKNOWN = "unknown"
        private const val ROWS = "rows"
    }
}
