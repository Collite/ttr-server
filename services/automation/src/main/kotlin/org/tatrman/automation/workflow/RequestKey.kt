// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * A request's key against the request a workflow declares, and what a run returns against its declared result.
 * The declaration is the JSON schema the compiler writes: one
 * object of single values, each `integer`, `number`, `boolean` or `string` (with the format `date` or `date-time`), or
 * one of these and `null`. Whatever else a schema says is not understood here, and then no key fits.
 */
internal object RequestKey {
    fun problems(
        schema: JsonObject,
        key: JsonObject,
    ): List<String> {
        val unread = schema.keys - OF_OBJECT
        if (unread.isNotEmpty() || schema["type"].text() != "object") {
            return listOf("the declaration cannot be read here")
        }
        val properties = (schema["properties"] as? JsonObject).orEmpty()
        val open = (schema["additionalProperties"] as? JsonPrimitive)?.booleanOrNull != false
        return required(schema).filterNot { it in key }.map { "$it is missing" } +
            key.mapNotNull { (name, value) ->
                val declared = properties[name]
                when {
                    declared != null -> problem(declared, value)?.let { "$name $it" }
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
    ): String? {
        val unread = "is declared in a way that cannot be read here"
        if (declared !is JsonObject || (declared.keys - OF_VALUE).isNotEmpty()) return unread
        val types =
            when (val type = declared["type"]) {
                is JsonArray -> type.map { it.text() }
                else -> listOf(type.text())
            }
        val format = declared["format"]?.let { it.text() ?: return unread }
        if (types.isEmpty() || types.any { it !in TYPES } || (format != null && format !in FORMATS)) return unread
        if (types.any { fits(it, format, value) }) return null
        return "must be ${types.joinToString(" or ")}" + format?.let { " ($it)" }.orEmpty()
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

    private val OF_OBJECT = setOf("type", "additionalProperties", "required", "properties")
    private val OF_VALUE = setOf("type", "format")
    private val TYPES = setOf("integer", "number", "boolean", "string", "null")
    private val FORMATS = setOf("date", "date-time")
}

/** Whether a callback may go to an address. */
internal object CallbackAddress {
    /** The same scheme, host and port as [allowed], and its path or one under it. */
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
        if (uri.rawUserInfo != null || uri.rawFragment != null) return null
        val path = uri.rawPath.orEmpty()
        if (AMBIGUOUS.containsMatchIn(path) || path.split('/').any { it == "." || it == ".." }) return null
        return Address(Triple(scheme, host, if (uri.port == -1) PORTS.getValue(scheme) else uri.port), path)
    }

    private val PORTS = mapOf("http" to 80, "https" to 443)

    /** An encoded dot, slash, backslash or percent sign, a parameter of a segment, and an empty segment. */
    private val AMBIGUOUS = Regex("%2e|%2f|%5c|%25|;|//", RegexOption.IGNORE_CASE)
}
