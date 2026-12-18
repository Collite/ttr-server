// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.tatrman.docwh.store.corpus.SpanRecord
import java.math.BigDecimal
import java.util.Arrays

/**
 * The JSON text the annotation plane stores and returns. A payload is kept in one form — compact, keys sorted by code
 * point (the fixtures' `payloadJson` form), numbers spelled as `jsonb` prints them (plain decimal: `1e-05` is
 * `0.00001`, `1.5e3` is `1500`, `1.50` stays) — whichever adapter holds it, so a JSONB round trip (which reorders keys
 * and re-spells numbers) never changes what a reader sees. Spans are stored with the proto JSON names, every field
 * written.
 */
object JsonText {
    /** `numeric`'s range, which `jsonb` numbers have (PostgreSQL §8.1.2): digits before the decimal point, and after. */
    const val NUMERIC_INTEGER_DIGITS = 131072
    const val NUMERIC_FRACTION_DIGITS = 16383
    private const val OUTSIDE_NUMERIC =
        "a number outside jsonb's numeric range ($NUMERIC_INTEGER_DIGITS digits before the point, " +
            "$NUMERIC_FRACTION_DIGITS after)"

    private val CODE_POINT_ORDER: Comparator<String> =
        Comparator { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }

    /**
     * [text] parsed and printed compact with sorted keys; throws [IllegalArgumentException] on text that is not JSON
     * (kotlinx's `SerializationException`) or holds a number outside `jsonb`'s numeric range. The parse recurses, so a
     * caller bounds the nesting first (`PayloadSchemas.violations` does, for every payload the writers store).
     */
    fun compact(text: String): String =
        Json.encodeToString(JsonElement.serializer(), sorted(Json.parseToJsonElement(text)))

    /** Whether [text] (JSON) holds U+0000 in any key or string, which `jsonb` refuses. */
    fun carriesNul(text: String): Boolean = carriesNul(Json.parseToJsonElement(text))

    fun spans(spans: List<SpanRecord>): String =
        buildJsonArray {
            spans.forEach { s ->
                add(
                    buildJsonObject {
                        put("unitId", s.unitId)
                        put("start", s.start)
                        put("end", s.end)
                    },
                )
            }
        }.toString()

    fun spansOf(text: String): List<SpanRecord> =
        Json.parseToJsonElement(text).jsonArray.map {
            val o = it.jsonObject
            SpanRecord(
                unitId = o.getValue("unitId").jsonPrimitive.long,
                start = o.getValue("start").jsonPrimitive.int,
                end = o.getValue("end").jsonPrimitive.int,
            )
        }

    private fun sorted(e: JsonElement): JsonElement =
        when (e) {
            is JsonObject -> {
                val entries = e.entries.sortedWith(compareBy(CODE_POINT_ORDER) { it.key })
                JsonObject(entries.associate { (key, value) -> key to sorted(value) })
            }
            is JsonArray -> JsonArray(e.map(::sorted))
            is JsonNull -> e
            is JsonPrimitive -> if (e.isString || e.booleanOrNull != null) e else plainNumber(e)
        }

    // numeric_out's spelling: BigDecimal.toPlainString keeps the scale (`1.50`) and never writes an exponent. The plain
    // form is bounded before it is built, to jsonb's numeric range: `1e400000000` is 17 bytes of JSON and 400 M digits.
    // precision − scale digits stand before the point (in Long: a scale near Int.MIN_VALUE overflows an Int), scale after.
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun plainNumber(e: JsonPrimitive): JsonPrimitive {
        val n =
            try {
                BigDecimal(e.content)
            } catch (x: NumberFormatException) {
                throw IllegalArgumentException(OUTSIDE_NUMERIC, x) // a scale past an Int: `1e2147483649`
            }
        require(n.precision().toLong() - n.scale() <= NUMERIC_INTEGER_DIGITS && n.scale() <= NUMERIC_FRACTION_DIGITS) {
            OUTSIDE_NUMERIC
        }
        return JsonUnquotedLiteral(n.toPlainString())
    }

    private fun carriesNul(e: JsonElement): Boolean =
        when (e) {
            is JsonObject -> e.entries.any { (key, value) -> '\u0000' in key || carriesNul(value) }
            is JsonArray -> e.any(::carriesNul)
            is JsonPrimitive -> e.isString && '\u0000' in e.content
        }
}
