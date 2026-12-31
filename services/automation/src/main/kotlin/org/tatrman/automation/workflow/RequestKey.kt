// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.net.URI
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * A request's key against the request a workflow declares, and what a run returns against its declared result.
 * The declaration is the JSON schema the compiler writes: one object of single values, each `integer`, `number`,
 * `boolean` or `string` (with the format `date` or `date-time`), or one of these and `null`. A `number` may have a
 * `precision` and a `scale`: then a value with more digits does not fit a request, and is not rounded. A key that is not
 * known here is passed over; another `type` or `format` is not understood, and then no key fits.
 */
internal object RequestKey {
    fun problems(
        schema: JsonObject,
        key: JsonObject,
    ): List<String> = problems(schema, key, digits = true)

    /** The digits of a decimal are not among them: a run does not fail at its return, after its writes, for those. */
    fun resultProblems(
        schema: JsonObject,
        returned: JsonObject,
    ): List<String> = problems(schema, returned, digits = false)

    /** The keys of a declaration that are passed over, each with the field it stands at, or null for the object. */
    fun unknownKeys(schema: JsonObject): List<Pair<String?, String>> =
        (schema.keys - OF_OBJECT).map { null to it } +
            (schema["properties"] as? JsonObject).orEmpty().flatMap { (name, declared) ->
                ((declared as? JsonObject)?.keys.orEmpty() - OF_VALUE).map { name to it }
            }

    private fun problems(
        schema: JsonObject,
        key: JsonObject,
        digits: Boolean,
    ): List<String> {
        if (schema["type"].text() != "object") return listOf("the declaration cannot be read here")
        val properties = (schema["properties"] as? JsonObject).orEmpty()
        val open = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false
        return required(schema).filterNot { it in key }.map { "$it is missing" } +
            key.mapNotNull { (name, value) ->
                val declared = properties[name]
                when {
                    declared != null -> problem(declared, value, digits)?.let { "$name $it" }
                    open -> null
                    else -> "$name is not declared"
                }
            }
    }

    fun required(schema: JsonObject): List<String> =
        (schema["required"] as? JsonArray).orEmpty().mapNotNull { it.text() }

    private fun problem(
        declared: JsonElement,
        value: JsonElement,
        digits: Boolean,
    ): String? {
        val (types, format, allowed) = Declared.of(declared) ?: return "is declared in a way that cannot be read here"
        if (types.none { fits(it, format, value) }) {
            return "must be ${types.joinToString(" or ")}" + format?.let { " ($it)" }.orEmpty()
        }
        if (!digits || value == JsonNull) return null
        return allowed?.problem(BigDecimal((value as JsonPrimitive).content))
    }

    /** Whether the service knows what a value declared so is. */
    fun isReadable(declared: JsonElement): Boolean = Declared.of(declared) != null

    /** What a declaration says of one value. */
    private data class Declared(
        val types: List<String?>,
        val format: String?,
        val digits: Digits?,
    ) {
        companion object {
            /** Null when it cannot be read. */
            fun of(declared: JsonElement): Declared? {
                if (declared !is JsonObject) return null
                val types =
                    when (val type = declared["type"]) {
                        is JsonArray -> type.map { it.text() }
                        else -> listOf(type.text())
                    }
                val format = declared["format"]?.let { it.text() ?: return null }
                if (types.isEmpty() || types.any { it !in TYPES } || (format != null && format !in FORMATS)) return null
                val hasDigits = "precision" in declared || "scale" in declared
                return Declared(types, format, if (hasDigits) Digits.of(declared, types) ?: return null else null)
            }
        }
    }

    /** The most digits a decimal has [before] and [after] the point. */
    private class Digits(
        private val before: Int,
        private val after: Int,
    ) {
        /** By the value: zeros at the end after the point do not count, and zero has no digit before it. */
        fun problem(value: BigDecimal): String? {
            // An exponent can make the difference larger than an Int.
            val long = value.signum() != 0 && value.precision().toLong() - value.scale() > before
            // Zeros are taken off only behind the point: off a huge exponent it would throw.
            val fine = value.scale() > after && value.stripTrailingZeros().scale() > after
            return when {
                long && fine -> "must have at most $before digits before the point and at most $after after it"
                long -> "must have at most $before digits before the point"
                fine -> "must have at most $after digits after the point"
                else -> null
            }
        }

        companion object {
            private const val MAX_PRECISION = 38

            /** Null when the two do not say how many digits a number has. */
            fun of(
                declared: JsonObject,
                types: List<String?>,
            ): Digits? {
                if ((types - "null").singleOrNull() != "number") return null
                val precision = declared.whole("precision")?.takeIf { it in 1..MAX_PRECISION } ?: return null
                val scale = declared.whole("scale")?.takeIf { it in 0..precision } ?: return null
                return Digits(precision - scale, scale)
            }

            private fun JsonObject.whole(name: String): Int? =
                (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        }
    }

    private fun fits(
        type: String?,
        format: String?,
        value: JsonElement,
    ): Boolean {
        if (type == "null") return value == JsonNull
        if (value !is JsonPrimitive || value == JsonNull) return false
        if (type == "string") return value.isString && of(format, value.content)
        if (value.isString) return false
        val number = value.content.toBigDecimalOrNull()
        return when (type) {
            "boolean" -> value.booleanOrNull != null
            "number" -> number != null
            // As the model's integer is: 64 bits, and `1.0` is the number 1.
            else -> number != null && runCatching { number.longValueExact() }.isSuccess
        }
    }

    private fun of(
        format: String?,
        text: String,
    ): Boolean =
        try {
            when (format) {
                "date" -> LocalDate.parse(text)
                "date-time" -> OffsetDateTime.parse(text)
            }
            true
        } catch (_: DateTimeException) {
            false
        }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private val OF_VALUE = setOf("type", "format", "precision", "scale")
    private val OF_OBJECT = setOf("type", "additionalProperties", "required", "properties")
    private val TYPES = setOf("integer", "number", "boolean", "string", "null")
    private val FORMATS = setOf("date", "date-time")
}

/** Whether a callback may go to an address. */
internal object CallbackAddress {
    /** A query often holds a secret, and the address is stored and shown to operators. */
    fun hasQuery(address: String): Boolean = '?' in address.substringBefore('#')

    /** The same scheme, host and port as [allowed], and its path or one under it. Neither may have a query. */
    fun isUnder(
        address: String,
        allowed: String,
    ): Boolean {
        val at = parse(address) ?: return false
        val base = parse(allowed) ?: return false
        val under = base.path.trimEnd('/')
        return at.origin == base.origin && (at.path.trimEnd('/') == under || at.path.startsWith("$under/"))
    }

    private data class Address(
        val origin: Triple<String, String, Int>,
        val path: String,
    )

    /** Null for an address that another reader may take for another place than it seems to name. */
    private fun parse(text: String): Address? {
        val uri = runCatching { URI(text) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it in PORTS } ?: return null
        val host = uri.host?.lowercase() ?: return null
        if (uri.port != -1 && uri.port !in 1..65_535) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath.orEmpty()
        if (AMBIGUOUS.containsMatchIn(path) || path.split('/').any { it == "." || it == ".." }) return null
        return Address(Triple(scheme, host, if (uri.port == -1) PORTS.getValue(scheme) else uri.port), path)
    }

    private val PORTS = mapOf("http" to 80, "https" to 443)

    /** An encoded dot, slash, backslash or percent sign, a parameter of a segment, and an empty segment. */
    private val AMBIGUOUS = Regex("%2e|%2f|%5c|%25|;|//", RegexOption.IGNORE_CASE)
}
