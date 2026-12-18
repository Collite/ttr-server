// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.age

import java.math.BigDecimal

/**
 * A value of Apache AGE's `agtype`, as read from its text form over JDBC
 * (`ResultSet.getString` on an `agtype` column). The text form is JSON extended
 * with type annotations: `{…}::vertex`, `{…}::edge`, `[…]::path`, `3::numeric`,
 * and the floats `NaN` / `Infinity` / `-Infinity` (forms observed on AGE 1.8.0 for
 * PG18). An SQL NULL column (a Cypher `null` return) is read as
 * [Null] by [Agtype.parseOrNull].
 */
sealed interface AgtypeValue {
    data object Null : AgtypeValue

    data class Bool(
        val value: Boolean,
    ) : AgtypeValue

    data class Integer(
        val value: Long,
    ) : AgtypeValue

    data class Float(
        val value: Double,
    ) : AgtypeValue

    data class Numeric(
        val value: BigDecimal,
    ) : AgtypeValue

    data class Str(
        val value: String,
    ) : AgtypeValue

    data class AList(
        val items: List<AgtypeValue>,
    ) : AgtypeValue

    data class AMap(
        val entries: Map<String, AgtypeValue>,
    ) : AgtypeValue

    /** A vertex: [id] is AGE's internal graphid, [properties] carry the corpus key (`id` or `qname`). */
    data class Vertex(
        val id: Long,
        val label: String,
        val properties: Map<String, AgtypeValue>,
    ) : AgtypeValue

    data class Edge(
        val id: Long,
        val label: String,
        val startId: Long,
        val endId: Long,
        val properties: Map<String, AgtypeValue>,
    ) : AgtypeValue

    /** Alternating vertex, edge, vertex, … */
    data class Path(
        val elements: List<AgtypeValue>,
    ) : AgtypeValue

    /** The plain Kotlin value of a scalar (Long, Double, BigDecimal, String, Boolean) or null. */
    fun scalar(): Any? =
        when (this) {
            Null -> null
            is Bool -> value
            is Integer -> value
            is Float -> value
            is Numeric -> value
            is Str -> value
            else -> error("not a scalar agtype: $this")
        }
}

class AgtypeParseException(
    message: String,
) : RuntimeException(message)

object Agtype {
    fun parse(text: String): AgtypeValue {
        val p = Parser(text)
        val v = p.value()
        p.skipWs()
        if (!p.atEnd()) throw AgtypeParseException("trailing input at ${p.pos} in agtype: $text")
        return v
    }

    fun parseOrNull(text: String?): AgtypeValue = if (text == null) AgtypeValue.Null else parse(text)

    /**
     * Render a parameter map as agtype input text (JSON; AGE's parser accepts it).
     * Values: null, String, Boolean, Int/Long, Float/Double, Collection, Map<String, *>.
     */
    fun literal(value: Any?): String = buildString { write(value) }

    private fun StringBuilder.write(value: Any?) {
        when (value) {
            null -> append("null")
            is String -> writeString(value)
            is Boolean -> append(value)
            is Int, is Long, is Short -> append(value)
            is Double -> {
                require(value.isFinite()) { "non-finite double in an agtype parameter" }
                append(value)
            }
            is kotlin.Float -> write(value.toDouble())
            is BigDecimal -> append(value.toPlainString())
            is Collection<*> -> {
                append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) append(", ")
                    write(v)
                }
                append(']')
            }
            is Map<*, *> -> {
                append('{')
                value.entries.forEachIndexed { i, (k, v) ->
                    if (i > 0) append(", ")
                    writeString(k as String)
                    append(": ")
                    write(v)
                }
                append('}')
            }
            else -> throw IllegalArgumentException("unsupported agtype parameter type ${value::class}")
        }
    }

    private fun StringBuilder.writeString(s: String) {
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

    private class Parser(
        private val s: String,
    ) {
        var pos = 0

        fun atEnd() = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun value(): AgtypeValue {
            skipWs()
            if (atEnd()) fail("unexpected end")
            val v =
                when (val c = s[pos]) {
                    '{' -> obj()
                    '[' -> list()
                    '"' -> AgtypeValue.Str(string())
                    else ->
                        when {
                            s.startsWith("null", pos) -> keyword("null", AgtypeValue.Null)
                            s.startsWith("true", pos) -> keyword("true", AgtypeValue.Bool(true))
                            s.startsWith("false", pos) -> keyword("false", AgtypeValue.Bool(false))
                            s.startsWith("NaN", pos) -> keyword("NaN", AgtypeValue.Float(Double.NaN))
                            s.startsWith(
                                "Infinity",
                                pos,
                            ) -> keyword("Infinity", AgtypeValue.Float(Double.POSITIVE_INFINITY))
                            s.startsWith(
                                "-Infinity",
                                pos,
                            ) -> keyword("-Infinity", AgtypeValue.Float(Double.NEGATIVE_INFINITY))
                            c == '-' || c.isDigit() -> number()
                            else -> fail("unexpected '$c'")
                        }
                }
            return annotate(v)
        }

        private fun keyword(
            word: String,
            v: AgtypeValue,
        ): AgtypeValue {
            pos += word.length
            return v
        }

        /** Apply a trailing `::vertex` / `::edge` / `::path` / `::numeric` / `::float` / `::integer`. */
        private fun annotate(v: AgtypeValue): AgtypeValue {
            if (!s.startsWith("::", pos)) return v
            pos += 2
            val start = pos
            while (pos < s.length && s[pos].isLetter()) pos++
            return when (val ann = s.substring(start, pos)) {
                "vertex" -> toVertex(v)
                "edge" -> toEdge(v)
                "path" -> AgtypeValue.Path((v as? AgtypeValue.AList ?: fail("path is not a list")).items)
                "numeric" ->
                    when (v) {
                        is AgtypeValue.Integer -> AgtypeValue.Numeric(BigDecimal(v.value))
                        is AgtypeValue.Float -> AgtypeValue.Numeric(BigDecimal(v.value.toString()))
                        is AgtypeValue.Numeric -> v
                        else -> fail("numeric annotation on $v")
                    }
                "float" -> AgtypeValue.Float((v.scalar() as Number).toDouble())
                "integer" -> AgtypeValue.Integer((v.scalar() as Number).toLong())
                else -> fail("unknown agtype annotation ::$ann")
            }
        }

        private fun toVertex(v: AgtypeValue): AgtypeValue.Vertex {
            val m = (v as? AgtypeValue.AMap ?: fail("vertex is not a map")).entries
            return AgtypeValue.Vertex(
                id = m.long("id"),
                label = m.str("label"),
                properties = (m["properties"] as? AgtypeValue.AMap)?.entries ?: emptyMap(),
            )
        }

        private fun toEdge(v: AgtypeValue): AgtypeValue.Edge {
            val m = (v as? AgtypeValue.AMap ?: fail("edge is not a map")).entries
            return AgtypeValue.Edge(
                id = m.long("id"),
                label = m.str("label"),
                startId = m.long("start_id"),
                endId = m.long("end_id"),
                properties = (m["properties"] as? AgtypeValue.AMap)?.entries ?: emptyMap(),
            )
        }

        private fun Map<String, AgtypeValue>.long(k: String): Long =
            (this[k] as? AgtypeValue.Integer)?.value ?: fail("missing integer '$k'")

        private fun Map<String, AgtypeValue>.str(k: String): String =
            (this[k] as? AgtypeValue.Str)?.value ?: fail("missing string '$k'")

        private fun obj(): AgtypeValue.AMap {
            pos++ // {
            val out = LinkedHashMap<String, AgtypeValue>()
            skipWs()
            if (peek() == '}') {
                pos++
                return AgtypeValue.AMap(out)
            }
            while (true) {
                skipWs()
                if (peek() != '"') fail("expected a key")
                val k = string()
                skipWs()
                expect(':')
                out[k] = value()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return AgtypeValue.AMap(out)
                    }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun list(): AgtypeValue.AList {
            pos++ // [
            val out = mutableListOf<AgtypeValue>()
            skipWs()
            if (peek() == ']') {
                pos++
                return AgtypeValue.AList(out)
            }
            while (true) {
                out += value()
                skipWs()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return AgtypeValue.AList(out)
                    }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun string(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                when (val c = s[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) fail("dangling escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("short \\u escape")
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar())
                                pos += 4
                            }
                            else -> fail("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun number(): AgtypeValue {
            val start = pos
            if (peek() == '-') pos++
            while (pos < s.length && s[pos].isDigit()) pos++
            var floating = false
            if (pos < s.length && s[pos] == '.') {
                floating = true
                pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                floating = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                while (pos < s.length && s[pos].isDigit()) pos++
            }
            val text = s.substring(start, pos)
            if (text == "-" || text.isEmpty()) fail("bad number")
            return if (floating) {
                AgtypeValue.Float(text.toDouble())
            } else {
                text.toLongOrNull()?.let { AgtypeValue.Integer(it) } ?: AgtypeValue.Numeric(BigDecimal(text))
            }
        }

        private fun peek(): Char = if (atEnd()) fail("unexpected end") else s[pos]

        private fun expect(c: Char) {
            if (peek() != c) fail("expected '$c'")
            pos++
        }

        fun fail(msg: String): Nothing = throw AgtypeParseException("$msg at $pos in agtype: $s")
    }
}
