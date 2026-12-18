// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Arrays

/**
 * The canonical text of a DX fixture uses sorted keys, 2-space indent, `"key": value`,
 * one array item per line, verbatim non-ASCII and a trailing newline. This matches
 * Python's `json.dumps(v, sort_keys=True, indent=2, ensure_ascii=False) + "\n"`.
 * Keys sort by code point, as Python's do. Number text is kept as given. Fixtures
 * use decimals Python and Kotlin print alike (for example `0.91` instead of `1e-05`).
 * Core's `SchemaJson` and this printer use the shared `canonical.sample.json` fixture.
 */
object CanonicalJson {
    /** Python's key order — a UTF-16 compare would put U+1F642 (a surrogate pair) before U+FF01. */
    private val CODE_POINT_ORDER: Comparator<String> =
        Comparator { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }

    fun print(element: JsonElement): String = buildString { write(element, 0) }.plus("\n")

    private fun StringBuilder.write(
        e: JsonElement,
        level: Int,
    ) {
        when (e) {
            is JsonObject ->
                if (e.isEmpty()) {
                    append("{}")
                } else {
                    append("{\n")
                    e.entries.sortedWith(compareBy(CODE_POINT_ORDER) { it.key }).forEachIndexed { i, (k, v) ->
                        if (i > 0) append(",\n")
                        indent(level + 1)
                        string(k)
                        append(": ")
                        write(v, level + 1)
                    }
                    append('\n')
                    indent(level)
                    append('}')
                }
            is JsonArray ->
                if (e.isEmpty()) {
                    append("[]")
                } else {
                    append("[\n")
                    e.forEachIndexed { i, v ->
                        if (i > 0) append(",\n")
                        indent(level + 1)
                        write(v, level + 1)
                    }
                    append('\n')
                    indent(level)
                    append(']')
                }
            JsonNull -> append("null")
            is JsonPrimitive -> if (e.isString) string(e.content) else append(e.content)
        }
    }

    private fun StringBuilder.indent(level: Int) {
        repeat(level) { append("  ") }
    }

    /** Python's `ensure_ascii=False` escaping: `"` `\` and the C0 controls; nothing else. */
    private fun StringBuilder.string(s: String) {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
