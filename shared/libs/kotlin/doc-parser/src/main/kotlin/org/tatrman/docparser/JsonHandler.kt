// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docparser

/**
 * One section of a JSON document: its [title] (the title field's string, or null), its [text] (the named text fields'
 * strings joined by `\n\n`) and, per code point of [text], the code-point offset in the raw document it was decoded
 * from ([rawOffsets]; -1 for the `\n\n` between two fields, which the raw text does not hold).
 */
class JsonSection(
    val title: String?,
    val text: String,
    val rawOffsets: IntArray,
)

/** The raw text is not JSON, or not the shape [parseJsonSections] cuts (an object, or an array of objects). */
class JsonShapeException(
    message: String,
) : IllegalArgumentException(message)

/**
 * Parses JSON sections. An array yields one section per element, and an object
 * is one section. A section's text is the string fields named by [textFields] that the element has, in that order,
 * joined by `\n\n`; its title is [titleField]'s string. A field that is not a string, or is missing, is left out.
 *
 * The scanner keeps where each decoded code point came from, so a span a connector wrote over the raw text
 * (`{unitIdx: -1, start, end}`) maps exactly onto the section’s text, escapes included (`\"`, `\n`,
 * `é` and surrogate pairs decode to one code point that maps to the escape's first raw code point). Offsets are
 * code points of [raw] as given — the caller decodes the bytes once and uses that text for both.
 *
 * This entry point returns sections. [DocumentParser] continues to read JSON as plain text
 * when no specific text handler applies.
 */
fun parseJsonSections(
    raw: String,
    textFields: List<String> = listOf("title", "body"),
    titleField: String = "title",
): List<JsonSection> {
    val cps = raw.codePoints().toArray()
    val root = JsonScanner(cps).document()
    val elements =
        when (root) {
            is JsonScanner.Value.Arr -> root.items
            is JsonScanner.Value.Obj -> listOf(root)
            else -> throw JsonShapeException("a JSON document to split is an object or an array of objects")
        }
    return elements.mapIndexed { i, e ->
        val obj = e as? JsonScanner.Value.Obj ?: throw JsonShapeException("element $i is not an object")
        val parts = textFields.mapNotNull { obj.fields[it] as? JsonScanner.Value.Str }
        val text = StringBuilder()
        val offsets = ArrayList<Int>()
        parts.forEachIndexed { k, s ->
            if (k > 0) {
                text.append("\n\n")
                offsets += -1
                offsets += -1
            }
            s.codePoints.forEachIndexed { j, cp ->
                text.appendCodePoint(cp)
                offsets += s.rawOffsets[j]
            }
        }
        JsonSection((obj.fields[titleField] as? JsonScanner.Value.Str)?.text, text.toString(), offsets.toIntArray())
    }
}

/** A strict RFC 8259 reader over code points that records the raw offset of every string code point. */
private class JsonScanner(
    private val cps: IntArray,
) {
    sealed interface Value {
        class Str(
            val codePoints: IntArray,
            val rawOffsets: IntArray,
        ) : Value {
            val text: String get() = String(codePoints, 0, codePoints.size)
        }

        class Obj(
            val fields: Map<String, Value>,
        ) : Value

        class Arr(
            val items: List<Value>,
        ) : Value

        data object Other : Value
    }

    private var pos = 0

    fun document(): Value {
        val v = value()
        ws()
        if (pos != cps.size) fail("end of input")
        return v
    }

    private fun fail(expected: String): Nothing =
        throw JsonShapeException("invalid JSON at code point $pos: expected $expected")

    private fun ws() {
        while (pos < cps.size &&
            (cps[pos] == ' '.code || cps[pos] == '\t'.code || cps[pos] == '\n'.code || cps[pos] == '\r'.code)
        ) {
            pos++
        }
    }

    private fun value(): Value {
        ws()
        if (pos >= cps.size) fail("a value")
        return when (cps[pos]) {
            '{'.code -> obj()
            '['.code -> arr()
            '"'.code -> str()
            else -> scalar()
        }
    }

    private fun obj(): Value.Obj {
        pos++ // {
        val fields = linkedMapOf<String, Value>()
        ws()
        if (pos < cps.size && cps[pos] == '}'.code) {
            pos++
            return Value.Obj(fields)
        }
        while (true) {
            ws()
            if (pos >= cps.size || cps[pos] != '"'.code) fail("a key")
            val key = str().text
            ws()
            if (pos >= cps.size || cps[pos] != ':'.code) fail("':'")
            pos++
            fields[key] = value()
            ws()
            when {
                pos < cps.size && cps[pos] == ','.code -> pos++
                pos < cps.size && cps[pos] == '}'.code -> {
                    pos++
                    return Value.Obj(fields)
                }
                else -> fail("',' or '}'")
            }
        }
    }

    private fun arr(): Value.Arr {
        pos++ // [
        val items = mutableListOf<Value>()
        ws()
        if (pos < cps.size && cps[pos] == ']'.code) {
            pos++
            return Value.Arr(items)
        }
        while (true) {
            items += value()
            ws()
            when {
                pos < cps.size && cps[pos] == ','.code -> pos++
                pos < cps.size && cps[pos] == ']'.code -> {
                    pos++
                    return Value.Arr(items)
                }
                else -> fail("',' or ']'")
            }
        }
    }

    private fun str(): Value.Str {
        pos++ // opening quote
        val out = ArrayList<Int>()
        val raw = ArrayList<Int>()
        while (true) {
            if (pos >= cps.size) fail("a closing quote")
            val at = pos
            val c = cps[pos++]
            when {
                c == '"'.code -> return Value.Str(out.toIntArray(), raw.toIntArray())
                c == '\\'.code -> {
                    if (pos >= cps.size) fail("an escape")
                    val e = cps[pos++]
                    val decoded =
                        when (e) {
                            '"'.code, '\\'.code, '/'.code -> e
                            'b'.code -> '\b'.code
                            'f'.code -> 0x0C
                            'n'.code -> '\n'.code
                            'r'.code -> '\r'.code
                            't'.code -> '\t'.code
                            'u'.code -> unicodeEscape()
                            else -> fail("a valid escape")
                        }
                    out += decoded
                    raw += at
                }
                c < 0x20 -> fail("no raw control character in a string")
                else -> {
                    out += c
                    raw += at
                }
            }
        }
    }

    /** `\uXXXX`, joined with a following `\uXXXX` low surrogate into one code point (the pair maps to its first). */
    private fun unicodeEscape(): Int {
        val high = hex4()
        if (Character.isHighSurrogate(high.toChar()) &&
            pos + 1 < cps.size &&
            cps[pos] == '\\'.code &&
            cps[pos + 1] == 'u'.code
        ) {
            val save = pos
            pos += 2
            val low = hex4()
            if (Character.isLowSurrogate(low.toChar())) return Character.toCodePoint(high.toChar(), low.toChar())
            pos = save
        }
        return high
    }

    private fun hex4(): Int {
        if (pos + 4 > cps.size) fail("four hex digits")
        var v = 0
        repeat(4) {
            val d = Character.digit(cps[pos++], 16)
            if (d < 0) fail("a hex digit")
            v = v * 16 + d
        }
        return v
    }

    /** A number, `true`, `false` or `null` — checked for shape, its value not kept (no section reads one). */
    private fun scalar(): Value {
        val start = pos
        while (pos < cps.size && cps[pos] !in STOP) pos++
        val word = String(cps, start, pos - start)
        if (word != "true" && word != "false" && word != "null" && !NUMBER.matches(word)) fail("a value")
        return Value.Other
    }

    private companion object {
        val STOP = setOf(','.code, ']'.code, '}'.code, ' '.code, '\t'.code, '\n'.code, '\r'.code)
        val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")
    }
}
