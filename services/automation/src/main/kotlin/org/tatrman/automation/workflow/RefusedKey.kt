// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.journal.NUL

/** The key that the record of a refused request keeps. */
internal object RefusedKey {
    const val MAX_BYTES = 2_048

    /**
     * [key], when it is one that the asked piece could have taken by [declared] and that is not too long; else null.
     * A key that jsonb refuses would take the whole record with it.
     */
    fun of(
        key: JsonElement?,
        declared: JsonObject?,
    ): JsonObject? {
        if (key !is JsonObject || declared == null) return null
        // No text is made of a key that is far too long.
        if (key.least() > MAX_BYTES || key.toString().toByteArray().size > MAX_BYTES) return null
        if (RunRequest.texts(key).any { NUL in it }) return null
        // It refuses the words and numbers that the parser takes and JSON does not have.
        if (runCatching { RunRequest.canonical(key) }.onFailure(EndOfMemory::tell).isFailure) return null
        return key.takeIf { RequestKey.problems(declared, it).isEmpty() }
    }

    /** The bytes that the text of this has at the least. */
    private fun JsonElement.least(): Long =
        when (this) {
            is JsonPrimitive -> content.length.toLong()
            is JsonArray -> size + sumOf { it.least() }
            is JsonObject -> size + entries.sumOf { (name, value) -> name.length + value.least() }
        }
}
