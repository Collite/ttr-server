// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** How many bytes the text of a JSON value has in UTF-8, counted without making that text. */
internal object JsonSize {
    fun of(element: JsonElement): Long =
        when (element) {
            is JsonObject -> 2 + commas(element.size) + element.entries.sumOf { quoted(it.key) + 1 + of(it.value) }
            is JsonArray -> 2 + commas(element.size) + element.sumOf(::of)
            is JsonPrimitive -> if (element.isString) quoted(element.content) else utf8(element.content) { 1 }
        }

    /** Between so many items of a list. */
    fun commas(items: Int): Int = (items - 1).coerceAtLeast(0)

    /** [text] as a JSON string, with its quotes, and without the characters that are [left] out of it. */
    fun quoted(
        text: String,
        left: Char? = null,
    ): Long = 2 + utf8(text) { if (it == left) 0 else escaped(it) }

    /** [ascii] says how many bytes a character of ASCII takes, 0 for one that is not there. */
    private inline fun utf8(
        text: String,
        ascii: (Char) -> Int,
    ): Long {
        var bytes = 0L
        var high = false
        for (char in text) {
            val size =
                when {
                    char.code < 0x80 -> ascii(char)
                    char.code < 0x800 -> 2
                    // The two halves of a pair are 4 bytes. A half by itself has no bytes of its own: it becomes a "?".
                    char.isLowSurrogate() && high -> 3
                    char.isSurrogate() -> 1
                    else -> 3
                }
            if (size > 0) high = char.isHighSurrogate()
            bytes += size
        }
        return bytes
    }

    private fun escaped(char: Char): Int =
        when (char) {
            '"', '\\', '\n', '\r', '\t', '\b', '\u000C' -> 2
            else -> if (char < ' ') 6 else 1
        }
}
