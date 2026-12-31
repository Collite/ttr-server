// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import org.tatrman.ttrp.cases.CaseValue
import java.time.DateTimeException
import java.time.LocalDate

/**
 * What differs between the result that a case expects and the one that came, by the parts of the result. Of an object
 * the fields that the case writes are compared, and a list is compared whole. A value is read by the type of what came.
 *
 * Numbers, flags and times are told, and names of the model. Of any other text only that it differs is told: it may
 * repeat a row that was read.
 */
internal object CaseComparison {
    /** A list of entries in a result. */
    private class Part(
        /** The field that says in one word what an entry came to. */
        val label: String,
        /** The fields by which an entry is found. */
        val found: Set<String>,
        /** The fields whose texts are names. */
        val names: Set<String>,
    )

    private val PARTS =
        mapOf(
            "decisions" to Part("route", setOf(STEP, CANDIDATE), setOf("recipe", "route")),
            "refused" to Part("reason", setOf(STEP, CANDIDATE), setOf("recipe", "reason", "names")),
            EFFECTS to
                Part("effect", setOf(STEP), setOf("operation", "effect", "refusedBy", "whose", "code", "why")),
            "rounds" to Part("outcome", setOf(STEP, ROUND), setOf("outcome", "failedAt")),
        )

    /**
     * Empty when nothing differs. [returned] are the steps of the writes for which the case says that the operation gave
     * a code. Why a write was refused is compared for these alone, for the words are the model's there; anywhere else
     * they are the service's own, and may be others in its next release.
     */
    fun differences(
        expected: CaseValue.Fields,
        came: JsonObject,
        returned: Set<String>,
    ): JsonObject {
        val all =
            expected.fields.mapValues { (name, value) ->
                val part = PARTS[name]
                when {
                    part != null -> entries(name, part, value, came[name], returned)
                    name == "failure" -> failure(value, came[name] ?: JsonNull)
                    else -> compared("", value, came.nested(name, value), named = name == "status")
                }
            }
        return JsonObject(all.filterValues { it.isNotEmpty() }.mapValues { JsonArray(it.value) })
    }

    /** What came under [name]. Where the case writes fields, a run that has none there has an empty object. */
    private fun JsonObject.nested(
        name: String,
        expected: CaseValue,
    ): JsonElement {
        val came = this[name] ?: JsonNull
        return if (came is JsonNull && expected is CaseValue.Fields) JsonObject(emptyMap()) else came
    }

    /** The message is the piece's own for a `fail`, and compared for that alone. */
    private fun failure(
        expected: CaseValue,
        came: JsonElement,
    ): List<JsonObject> {
        val failed = came as? JsonObject ?: return compared("", expected, came, named = true)
        if (expected !is CaseValue.Fields) return listOf(told(at(failed), differs()))
        val own = failed.text("kind") == "fail"
        val all =
            expected.fields.filterKeys { own || it != MESSAGE }.flatMap { (name, value) ->
                compared(name, value, failed[name] ?: JsonNull, named = name != MESSAGE)
            }
        val moved = all.any { it.text(FIELD) == STEP }
        return if (moved) all else all.map { told(at(failed), it) }
    }

    // The entries of a part.

    private fun entries(
        name: String,
        part: Part,
        expected: CaseValue,
        came: JsonElement?,
        returned: Set<String>,
    ): List<JsonObject> {
        val wanted =
            when (expected) {
                is CaseValue.Null -> emptyList()
                is CaseValue.Items ->
                    expected.items.map {
                        it as? CaseValue.Fields
                            ?: throw CaseValueException(it.line, "an entry of `$name:` is a mapping")
                    }
                else -> throw CaseValueException(expected.line, "`$name:` is a list")
            }
        val there = (came as? JsonArray).orEmpty().map { it as JsonObject }

        fun meant(
            one: CaseValue.Fields,
            other: JsonObject,
        ) = part.found.all { field ->
            one.fields[field]?.let { compared("", it, other[field] ?: JsonNull, named = true).isEmpty() } ?: true
        }

        fun fields(
            one: CaseValue.Fields,
            other: JsonObject,
        ): List<JsonObject> {
            val words = name != EFFECTS || other.text(STEP) in returned
            return one.fields.filterKeys { words || it != REASON }.flatMap { (field, value) ->
                compared(field, value, other[field] ?: JsonNull, named = field in part.names)
            }
        }

        // First those that are the same in everything, so that one wrong entry does not make others wrong.
        val whole = pairs(wanted, there) { one, other -> meant(one, other) && fields(one, other).isEmpty() }
        val missed = wanted.filterIndexed { i, _ -> whole[i] < 0 }
        val taken = whole.toSet()
        val left = there.filterIndexed { i, _ -> i !in taken }
        val near = pairs(missed, left, ::meant)
        val paired = near.toSet()
        return missed.flatMapIndexed { i, one ->
            left.getOrNull(near[i])?.let { other -> fields(one, other).map { told(at(other), it) } }
                ?: listOf(told(at(one), both(one.fields[part.label]?.let { shown(it, named = true) }, JsonNull)))
        } +
            left.filterIndexed { i, _ -> i !in paired }.map { told(at(it), both(JsonNull, it[part.label])) }
    }

    /**
     * For each of [ones] the place of its own among [others], or -1: as many pairs as [fit] lets there be. An entry that
     * fits several gives way to one that fits only its place.
     */
    private fun <A, B> pairs(
        ones: List<A>,
        others: List<B>,
        fit: (A, B) -> Boolean,
    ): IntArray {
        val own = IntArray(ones.size) { NONE }
        val taken = IntArray(others.size) { NONE }
        for (start in ones.indices) {
            val seenBy = IntArray(others.size) { NONE }
            val ask = ArrayDeque(listOf(start))
            var free = NONE
            while (free == NONE && ask.isNotEmpty()) {
                val one = ask.removeFirst()
                // Its own place first: a case has the order of the run that it was made from.
                for (step in others.indices) {
                    val other = (one + step) % others.size
                    if (seenBy[other] != NONE || !fit(ones[one], others[other])) continue
                    seenBy[other] = one
                    if (taken[other] == NONE) {
                        free = other
                        break
                    }
                    ask += taken[other]
                }
            }
            while (free != NONE) {
                val one = seenBy[free]
                val before = own[one]
                own[one] = free
                taken[free] = one
                free = before
            }
        }
        return own
    }

    // Values.

    /** What differs at [path] and below. [named] says that a text there is a name. */
    private fun compared(
        path: String,
        expected: CaseValue,
        came: JsonElement,
        named: Boolean,
    ): List<JsonObject> {
        fun here(difference: JsonObject): List<JsonObject> {
            val field = if (path.isEmpty()) emptyMap() else mapOf(FIELD to JsonPrimitive(path))
            return listOf(told(JsonObject(field), difference))
        }

        fun below(name: String) = if (path.isEmpty()) name else "$path.$name"

        return when (expected) {
            is CaseValue.Fields ->
                if (came is JsonObject || came is JsonNull) {
                    val all =
                        expected.fields.flatMap { (name, value) ->
                            compared(below(name), value, (came as? JsonObject)?.get(name) ?: JsonNull, named)
                        }
                    // An object is not nothing, whatever stands in it.
                    if (all.isEmpty() && came is JsonNull) here(differs()) else all
                } else {
                    here(differs())
                }
            is CaseValue.Items ->
                when {
                    came !is JsonArray -> here(differs())
                    came.size != expected.items.size -> {
                        val sizes = both(JsonPrimitive(expected.items.size), JsonPrimitive(came.size))
                        listOf(told(JsonObject(mapOf(FIELD to JsonPrimitive(below("length")))), sizes))
                    }
                    else -> expected.items.flatMapIndexed { i, it -> compared("$path[$i]", it, came[i], named) }
                }
            is CaseValue.Null, is CaseValue.Text ->
                if (same(expected, came)) emptyList() else here(both(shown(expected, named), shown(came, named)))
        }
    }

    private fun same(
        expected: CaseValue,
        came: JsonElement,
    ): Boolean {
        if (expected !is CaseValue.Text) return came is JsonNull
        if (came !is JsonPrimitive || came is JsonNull) return false
        val flag = came.booleanOrNull
        return when {
            came.isString -> expected.text == came.content || sameTime(expected.text, came.content)
            flag != null -> CaseValues.flag(expected) == flag
            else -> came.content.toBigDecimalOrNull()?.let { CaseValues.number(expected)?.compareTo(it) } == 0
        }
    }

    private fun sameTime(
        one: String,
        other: String,
    ): Boolean = CaseValues.time(one)?.let { at -> CaseValues.time(other)?.isEqual(at) } ?: false

    /** [value] as it may be told; null for a text that is no name, and for what is no single value. */
    private fun shown(
        value: CaseValue,
        named: Boolean,
    ): JsonElement? =
        when (value) {
            is CaseValue.Null -> JsonNull
            is CaseValue.Text ->
                CaseValues.number(value)?.let(::JsonPrimitive)
                    ?: CaseValues.flag(value)?.let(::JsonPrimitive)
                    ?: JsonPrimitive(value.text).takeIf { named || isTime(value.text) }
            else -> null
        }

    private fun shown(
        came: JsonElement,
        named: Boolean,
    ): JsonElement? = (came as? JsonPrimitive)?.takeIf { !it.isString || named || isTime(it.content) }

    private fun isTime(text: String): Boolean = CaseValues.time(text) != null || isDay(text)

    private fun isDay(text: String): Boolean =
        text.length == DAY.length &&
            try {
                LocalDate.parse(text)
                true
            } catch (_: DateTimeException) {
                false
            }

    // How it is told.

    private fun differs() = JsonObject(mapOf("differs" to JsonPrimitive(true)))

    /** An entry that only one of the two has is told by its label, and the other one is null. */
    private fun both(
        expected: JsonElement?,
        came: JsonElement?,
    ): JsonObject =
        if (expected == null || came == null) differs() else JsonObject(mapOf("expected" to expected, "came" to came))

    private fun told(
        where: JsonObject,
        what: JsonObject,
    ) = JsonObject(where + what)

    /** Which entry it is: its step, the key of its candidate, its round. */
    private fun at(entry: JsonObject): JsonObject = at { entry[it] }

    private fun at(entry: CaseValue.Fields): JsonObject = at { name -> entry.fields[name]?.let(::json) }

    private fun at(field: (String) -> JsonElement?): JsonObject =
        JsonObject(
            listOf(STEP to STEP, "key" to CANDIDATE, ROUND to ROUND)
                .mapNotNull { (told, name) -> field(name)?.let { told to it } }
                .toMap(),
        )

    private fun json(value: CaseValue): JsonElement =
        when (value) {
            is CaseValue.Fields -> JsonObject(value.fields.mapValues { json(it.value) })
            is CaseValue.Items -> JsonArray(value.items.map(::json))
            else -> checkNotNull(shown(value, named = true))
        }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private const val NONE = -1
    private const val DAY = "2026-01-31"
    private const val STEP = "step"
    private const val CANDIDATE = "candidate"
    private const val ROUND = "round"
    private const val REASON = "reason"
    private const val MESSAGE = "message"
    private const val EFFECTS = "effects"
    private const val FIELD = "field"
}
