// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.llm.LlmField
import org.tatrman.automation.llm.LlmField.Template.Companion.PARAMS
import org.tatrman.automation.llm.LlmField.Template.Companion.TEMPLATE
import org.tatrman.automation.llm.LlmShape.Companion.UNKNOWN
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.workflow.TypingAsk
import org.tatrman.automation.workflow.ValueType
import org.tatrman.automation.workflow.Values
import org.tatrman.automation.workflow.tag
import org.tatrman.ttrp.cases.CaseValue
import org.tatrman.ttrp.cases.LlmCase

/**
 * One text of a golden set, held against its [call]: what is asked, and whether an answer is right. It throws [CaseRefused]
 * for a case that no answer can make right, or that no run could ask. No message has a word of the case but its name: a
 * text can have slipped to any place of it, that of a field's name too.
 */
internal class GoldenQuestion(
    private val call: AskedLlmCall,
    private val case: LlmCase,
) {
    /** As it is told. The ledger takes no NUL. */
    val name: String = TypingAsk.clean(case.name)
    private val ask = call.about(parameters())
    private val expected = records().map { Record(it) }

    /** Null when nobody is asked, as in a run: the text is blank. */
    val prompt: String? get() = ask.prompts.single()

    /** What is wrong with these [records], as an answer has them; null when they are right. */
    fun wrong(records: List<Map<String, String>>): JsonObject? {
        val given = records.map { Record(it) }
        val missing = expected.without(given)
        val surplus = given.without(expected)
        if (missing.isEmpty() && surplus.isEmpty()) return null
        val differ = missing.isNotEmpty() && surplus.isNotEmpty() && missing.texts() != surplus.texts()
        return buildJsonObject {
            put(CASE, name)
            put(MISSING, missing.told())
            put("surplus", surplus.told())
            if (differ) put("textsDiffer", true)
        }
    }

    /** The same of a text that nobody is asked about. */
    fun wrongUnasked(): JsonObject? = wrong(ask.unasked(ask.rows.rows.single()))

    /** What is said of a text without an answer that could be compared; [why] is the name of a flag. */
    fun wrong(why: String): JsonObject =
        buildJsonObject {
            put(CASE, name)
            put(MISSING, expected.told())
            put(why, true)
        }

    private fun told(names: Set<String>) = names.joinToString { "`$it`" }.ifEmpty { "none" }

    private fun refuse(why: String): Nothing = throw CaseRefused("the case $name: $why")

    private fun read(
        value: CaseValue,
        type: String,
        what: String,
    ): Any? =
        try {
            CaseValues.of(value, type, what)
        } catch (e: CaseValueException) {
            refuse(e.detail)
        }

    private fun parameters(): Map<String, BoundValue> {
        val text = call.ofText ?: refuse("the call has no parameter of the type `text`, so no text can be asked about")
        val types =
            call.call.input.params
                .associate { it.name to it.type }
        val given = case.parameters.keys
        if (text in given) refuse("`$text` is what `text:` holds, and it stands under `parameters:` too")
        if ((given - types.keys).isNotEmpty()) {
            refuse("it has a parameter that is not the call's; beside the text the call has ${told(types.keys - text)}")
        }
        (types.keys - given - text).firstOrNull()?.let { refuse("it does not say the parameter `$it`") }
        val all = case.parameters + (text to case.text)
        return types.mapValues { (name, type) -> BoundValue(type, read(all.getValue(name), type, "`$name`")) }
    }

    /** The expected ones, in the form in which an answer is read. */
    private fun records(): List<Map<String, String>> {
        if (!call.call.out.rows && case.rows.size != 1) {
            refuse("it expects ${case.rows.size} records, and the call answers one record")
        }
        if (case.rows.isEmpty()) {
            refuse("it expects no record, which no answer may have; where nothing is found, one of `$UNKNOWN` says so")
        }
        return case.rows.map { row ->
            if ((row.fields.keys - call.fields.keys).isNotEmpty()) {
                refuse("it expects a field that is not the call's, which answers ${told(call.fields.keys)}")
            }
            (call.fields.keys - row.fields.keys).firstOrNull()?.let {
                refuse("it does not say `$it`, which the call answers")
            }
            call.fields.mapValues { (name, field) -> value(name, field, row.fields.getValue(name)) }
        }
    }

    private fun value(
        name: String,
        field: LlmField,
        value: CaseValue,
    ): String {
        val text = (value as? CaseValue.Text)?.text
        return when (field) {
            LlmField.FreeText -> text ?: refuse("`$name` is no text")
            is LlmField.ClosedItem ->
                text?.takeIf { it == UNKNOWN || it in field.items }
                    ?: refuse("`$name` is no item of its list, and not `$UNKNOWN`")
            is LlmField.Template -> if (text == UNKNOWN) UNKNOWN else template(name, field, value)
        }
    }

    /** An object with the two names, or that object as a text, which is how a step's column has it. */
    private fun template(
        name: String,
        field: LlmField.Template,
        value: CaseValue,
    ): String {
        val said = (value as? CaseValue.Text)?.let { parsed(it) } ?: value
        val answer =
            (said as? CaseValue.Fields)?.fields?.takeIf { it.keys == setOf(TEMPLATE, PARAMS) }
                ?: refuse("`$name` is neither a template with its parameters nor `$UNKNOWN`")
        val template = (answer.getValue(TEMPLATE) as? CaseValue.Text)?.text
        val params =
            template?.takeIf { it != UNKNOWN }?.let(field.templates::get)
                ?: refuse("`$name` names no template of its list; where none fits it is `$UNKNOWN` alone")
        val given =
            (answer.getValue(PARAMS) as? CaseValue.Fields)?.fields
                ?: refuse("`$name`: the parameters of the template `$template` are no mapping")
        if ((given.keys - params.keys).isNotEmpty()) {
            refuse("`$name`: it has a parameter that is not one of the template `$template`: ${told(params.keys)}")
        }
        (params.keys - given.keys).firstOrNull()?.let {
            refuse("`$name`: the template `$template` has `$it` too; where the text does not give it, it is null")
        }
        val typed =
            params.mapValues { (param, schema) ->
                parameter(given.getValue(param), schema, "`$param` of the template `$template`")
            }
        // As an answer is read, so that the two are written in one way.
        return field.read(name, JsonObject(mapOf(TEMPLATE to JsonPrimitive(template), PARAMS to JsonObject(typed))))
    }

    private fun parameter(
        value: CaseValue,
        schema: JsonObject,
        what: String,
    ): JsonElement {
        val type = checkNotNull(ValueType.of(schema, floats = false)) { "$what is of no known type" }
        val read = Values.json(read(value, type.tag, what))
        val items = schema["enum"] as? JsonArray ?: return read
        if (read != JsonNull && read != JsonPrimitive(UNKNOWN) && read !in items) refuse("$what is no item of its list")
        return read
    }

    /** Null when the text is no JSON. */
    private fun parsed(text: CaseValue.Text): CaseValue? {
        fun said(of: JsonElement): CaseValue =
            when (of) {
                is JsonNull -> CaseValue.Null(text.line)
                is JsonPrimitive -> CaseValue.Text(of.content, quoted = of.isString, text.line)
                is JsonArray -> CaseValue.Items(of.map(::said), text.line)
                is JsonObject -> CaseValue.Fields(of.mapValues { said(it.value) }, text.line)
            }
        return try {
            said(Json.parseToJsonElement(text.text))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** One record, expected or answered. */
    private inner class Record(
        record: Map<String, String>,
    ) {
        /** The free texts of it. */
        val texts: Map<String, String> =
            call.fields.filterValues { it == LlmField.FreeText }.mapValues { (name, _) ->
                record.getValue(name).replace(BLANKS, " ").trim(' ')
            }

        /** The rest, as it can be told: items, and templates with numbers, flags and days. */
        val told: JsonObject =
            JsonObject(
                (call.fields - texts.keys).mapValues { (name, field) ->
                    val value = record.getValue(name)
                    if (field is LlmField.Template && value != UNKNOWN) {
                        Json.parseToJsonElement(value)
                    } else {
                        JsonPrimitive(value)
                    }
                },
            )

        /** Two records are the same when these are. */
        val same: Any = texts to told.mapValues { byValue(it.value) }

        /** `5`, `5.0` and `5.00` are one number. */
        private fun byValue(of: JsonElement): Any =
            when (of) {
                is JsonObject -> of.mapValues { byValue(it.value) }
                is JsonPrimitive ->
                    of
                        .takeUnless { it.isString }
                        ?.content
                        ?.toBigDecimalOrNull()
                        ?.stripTrailingZeros() ?: of
                is JsonArray -> of
            }
    }

    /** Those that [others] do not have, each as often as it is there more. */
    private fun List<Record>.without(others: List<Record>): List<Record> {
        val left = others.groupingBy { it.same }.eachCountTo(mutableMapOf<Any, Int>())
        return filter { record ->
            val count = left[record.same] ?: 0
            left[record.same] = count - 1
            count <= 0
        }
    }

    private fun List<Record>.texts(): Set<Map<String, String>> = map { it.texts }.toSet()

    private fun List<Record>.told() = JsonArray(map { it.told })

    companion object {
        private const val CASE = "case"
        private const val MISSING = "missing"

        /** Of a text: its answer does not fit the schema, or a provider refused it. */
        const val UNFIT = "unfit"
        const val REFUSED = "refused"

        /** Also those that no regular `\s` is, as the one that does not break. */
        private val BLANKS = Regex("[\\s\\p{Z}]+")
    }
}
