// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Arrays

/** A `when:` expression that does not parse; [code] is the slug the shared `when-cases.json` table names. */
class PredicateSyntaxException(
    val position: Int,
    val expected: String,
) : IllegalArgumentException("predicate/syntax at $position: $expected") {
    val code = "predicate/syntax"
}

/** One annotation as a predicate sees it: its registry type (`Mention`, `Import.review`, …) and its payload. */
data class PredicateAnnotation(
    val type: String,
    val payload: JsonObject,
)

/**
 * The `when:` predicate of a manifest: a closed, typed grammar over the annotations of one unit
 * scope — `<Type>.<field> op literal`, `<Type> in [...]` (the type's `kind`), `exists(<Type>)`, `and`/`or`/`not`,
 * parentheses; `""` is always true. A field comparison is **existential**: true when any annotation of the type
 * satisfies it, false when none has the field (so `!=` on a missing field is false too).
 *
 * This is a port of docproc's `docproc/runtime/predicate.py`, not a second design: the two hosts are held to
 * one table, `shared/proto/fixtures/dx/when-cases.json` (40 cases), and every rule below is that
 * file's. Literals are JSON-typed as Python's `json.loads` types them: an integer and a float compare numerically and
 * exactly, a boolean is never a number, a string never equals a number, `null` equals only a present `null`. Strings
 * order by code point. A bare word is a string literal (`review_body`), except `true`/`false`/`null` and the keywords.
 * `exists` takes a type, never a field; its selector is a plain word (`exists(Chunk[chunk-recursive])` is refused, as
 * in Python).
 */
class WhenPredicate private constructor(
    val text: String,
    private val tree: Node,
) {
    /** The type names the expression reads, as written (`Mention[item]`, `Import.review.rating`, `SectionKind`). */
    val referencedNames: List<String> = buildList { collect(tree, this) }.distinct()

    fun evaluate(annotations: List<PredicateAnnotation>): Boolean = run(tree, annotations)

    // ── the tree ───────────────────────────────────────────────────────────────────────────────────────────────────

    private sealed interface Node

    private data object Always : Node

    private data class Not(
        val inner: Node,
    ) : Node

    private data class And(
        val left: Node,
        val right: Node,
    ) : Node

    private data class Or(
        val left: Node,
        val right: Node,
    ) : Node

    private data class Exists(
        val name: String,
    ) : Node

    private data class Compare(
        val name: String,
        val op: String,
        val value: Value?,
        val values: List<Value> = emptyList(),
    ) : Node

    /** A JSON value as Python's `json.loads` types it; [Other] is an array or an object (never equal, never ordered). */
    private sealed interface Value {
        data class Str(
            val s: String,
        ) : Value

        data class IntV(
            val v: BigInteger,
        ) : Value

        data class FloatV(
            val v: Double,
        ) : Value

        data class Bool(
            val v: Boolean,
        ) : Value

        data object Null : Value

        data object Other : Value
    }

    private fun collect(
        n: Node,
        out: MutableList<String>,
    ) {
        when (n) {
            Always -> Unit
            is Not -> collect(n.inner, out)
            is And -> {
                collect(n.left, out)
                collect(n.right, out)
            }
            is Or -> {
                collect(n.left, out)
                collect(n.right, out)
            }
            is Exists -> out += n.name
            is Compare -> out += n.name
        }
    }

    // ── evaluation ─────────────────────────────────────────────────────────────────────────────────────────────────

    private fun run(
        n: Node,
        annotations: List<PredicateAnnotation>,
    ): Boolean =
        when (n) {
            Always -> true
            is Not -> !run(n.inner, annotations)
            is And -> run(n.left, annotations) && run(n.right, annotations)
            is Or -> run(n.left, annotations) || run(n.right, annotations)
            is Exists -> annotations.any { matchesType(it, n.name) }
            is Compare -> annotations.any { a -> compareOn(a, n) }
        }

    private fun compareOn(
        a: PredicateAnnotation,
        n: Compare,
    ): Boolean {
        // Longest matching type prefix first: `Mention[item]` (the payload's kind), then the bare type.
        val selectors = listOfNotNull(pythonKind(a.payload["kind"])?.let { "${a.type}[$it]" }, a.type)
        for (selector in selectors) {
            val field =
                when {
                    n.name == selector -> "kind"
                    n.name.startsWith("$selector.") -> n.name.substring(selector.length + 1)
                    else -> continue
                }
            val found = pathValue(a.payload, field) ?: continue
            if (compare(found, n)) return true
        }
        return false
    }

    /** `f"{kind}"` for a truthy kind a selector word can spell: a non-empty string, or `True`. */
    private fun pythonKind(kind: JsonElement?): String? =
        when {
            kind == null || kind is JsonNull -> null
            kind is JsonPrimitive && kind.isString -> kind.content.ifEmpty { null }
            kind is JsonPrimitive && kind.content == "true" -> "True"
            else -> null
        }

    /** The value at a `.`-separated [field] path, or null when any step is missing (Python's `_MISSING`). */
    private fun pathValue(
        payload: JsonObject,
        field: String,
    ): Value? {
        var at: JsonElement = payload
        for (key in field.split(".")) {
            at = (at as? JsonObject)?.get(key) ?: return null
        }
        return valueOf(at)
    }

    private fun compare(
        a: Value,
        n: Compare,
    ): Boolean =
        when (n.op) {
            "in" -> n.values.any { equal(a, it) }
            "not in" -> n.values.none { equal(a, it) }
            "=" -> equal(a, n.value!!)
            "!=" -> !equal(a, n.value!!)
            else -> order(a, n.op, n.value!!)
        }

    companion object {
        private val EXISTS_TYPE =
            Regex("[A-Z][A-Za-z0-9_]*(?:\\[[A-Za-z0-9_]+\\])?|(?:Import|Record)\\.[A-Za-z_][A-Za-z0-9_]*")
        private val SELECTOR = Regex("(.+)\\[([^\\]]+)\\]")
        private val OPERATORS = setOf("=", "!=", "<", ">", "<=", ">=")
        private val NOT_LITERALS = setOf("NaN", "Infinity", "and", "or", "not", "exists", "in")

        /** Python's `\s` / `str.isspace()` for `str` patterns. */
        private const val WS =
            "[\\t\\n\\x0B\\f\\r\\x1C-\\x1F \\x85\\xA0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]"
        private val TOKEN =
            Regex(
                "$WS*(?:(\"(?:[^\"\\\\]|\\\\[^\\n])*\"|'(?:[^'\\\\]|\\\\[^\\n])*')" +
                    "|(-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)" +
                    "|([A-Za-z_][A-Za-z0-9_-]*)" +
                    "|(!=|>=|<=|[=><().,\\[\\]]))",
            ).toPattern()
        private val TRAILING_WS = Regex("$WS+\\z")

        private val CODE_POINT_ORDER: Comparator<String> =
            Comparator { a, b -> Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray()) }

        /** Parse [text]; throws [PredicateSyntaxException]. */
        fun parse(text: String): WhenPredicate {
            val tokens = tokenize(text)
            val parser = Parser(tokens, text.length)
            val tree = if (tokens.isEmpty()) Always else parser.or()
            if (parser.pos != tokens.size) throw PredicateSyntaxException(tokens[parser.pos].at, "end of input")
            return WhenPredicate(text, tree)
        }

        /** [type] matches [selector] by name, or `Type[kind]` by name and the payload's string `kind`. */
        fun matchesType(
            a: PredicateAnnotation,
            selector: String,
        ): Boolean {
            if (a.type == selector) return true
            val m = SELECTOR.matchEntire(selector) ?: return false
            val kind = a.payload["kind"]
            return a.type == m.groupValues[1] &&
                kind is JsonPrimitive &&
                kind !is JsonNull &&
                kind.isString &&
                kind.content == m.groupValues[2]
        }

        private enum class Kind { STRING, NUMBER, WORD, OP }

        private data class Token(
            val kind: Kind,
            val text: String,
            val at: Int,
        )

        private fun tokenize(text: String): List<Token> {
            val end = text.length - (TRAILING_WS.find(text)?.value?.length ?: 0)
            val matcher = TOKEN.matcher(text)
            val out = mutableListOf<Token>()
            var pos = 0
            while (pos < end) {
                matcher.region(pos, text.length)
                if (!matcher.lookingAt()) throw PredicateSyntaxException(pos, "a token")
                val (kind, group) =
                    when {
                        matcher.group(1) != null -> Kind.STRING to 1
                        matcher.group(2) != null -> Kind.NUMBER to 2
                        matcher.group(3) != null -> Kind.WORD to 3
                        else -> Kind.OP to 4
                    }
                out += Token(kind, matcher.group(group), matcher.start(group))
                pos = matcher.end()
            }
            return out
        }

        private class Parser(
            val tokens: List<Token>,
            val length: Int,
        ) {
            var pos = 0

            private fun at() = tokens.getOrNull(pos)?.at ?: length

            private fun fail(expected: String): Nothing = throw PredicateSyntaxException(at(), expected)

            private fun peek(text: String) = pos < tokens.size && tokens[pos].text == text

            private fun take(text: String): Boolean = peek(text).also { if (it) pos++ }

            private fun expect(text: String) {
                if (!take(text)) fail(text)
            }

            private fun word(): String {
                val t = tokens.getOrNull(pos)?.takeIf { it.kind == Kind.WORD } ?: fail("an identifier")
                pos++
                return t.text
            }

            private fun name(): String {
                val start = at()
                val b = StringBuilder(word())
                while (take(".")) b.append('.').append(word())
                if (take("[")) {
                    b.append('[').append(word())
                    expect("]")
                    b.append(']')
                    while (take(".")) b.append('.').append(word())
                }
                if (b[0] !in 'A'..'Z') throw PredicateSyntaxException(start, "a type (it starts uppercase)")
                return b.toString()
            }

            private fun literal(): Value {
                val t = tokens.getOrNull(pos) ?: fail("a literal")
                pos++
                return when (t.kind) {
                    Kind.STRING ->
                        if (t.text.startsWith('"')) {
                            Value.Str(jsonString(t))
                        } else {
                            // Single quotes unescape only \' and \\ — never Python escapes.
                            Value.Str(t.text.substring(1, t.text.length - 1).replace(Regex("\\\\(['\\\\])"), "$1"))
                        }
                    Kind.NUMBER -> numberOf(t.text)
                    Kind.WORD ->
                        when (t.text) {
                            in NOT_LITERALS -> throw PredicateSyntaxException(t.at, "a literal")
                            "true" -> Value.Bool(true)
                            "false" -> Value.Bool(false)
                            "null" -> Value.Null
                            else -> Value.Str(t.text)
                        }
                    Kind.OP -> throw PredicateSyntaxException(t.at, "a literal")
                }
            }

            fun or(): Node {
                var left = and()
                while (take("or")) left = Or(left, and())
                return left
            }

            private fun and(): Node {
                var left = unary()
                while (take("and")) left = And(left, unary())
                return left
            }

            private fun unary(): Node {
                if (take("not")) return Not(unary())
                if (take("(")) {
                    val inner = or()
                    expect(")")
                    return inner
                }
                if (take("exists")) {
                    expect("(")
                    val start = at()
                    val name = name()
                    if (!EXISTS_TYPE.matches(
                            name,
                        )
                    ) {
                        throw PredicateSyntaxException(start, "a type (exists takes no field)")
                    }
                    expect(")")
                    return Exists(name)
                }
                val name = name()
                val negate = take("not")
                if (take("in")) {
                    expect("[")
                    val values = mutableListOf<Value>()
                    if (!peek("]")) {
                        values += literal()
                        while (take(",")) values += literal()
                    }
                    expect("]")
                    return Compare(name, if (negate) "not in" else "in", null, values)
                }
                if (negate || pos >= tokens.size || tokens[pos].text !in OPERATORS) fail("an operator")
                val op = tokens[pos++].text
                return Compare(name, op, literal())
            }

            /** `json.loads` of a double-quoted token (strict: no raw control characters, only JSON escapes). */
            private fun jsonString(t: Token): String {
                val s = t.text
                val b = StringBuilder()
                var i = 1
                while (i < s.length - 1) {
                    val c = s[i]
                    when {
                        c == '\\' -> {
                            val e = s[i + 1]
                            when (e) {
                                '"', '\\', '/' -> b.append(e)
                                'b' -> b.append('\b')
                                'f' -> b.append('\u000C')
                                'n' -> b.append('\n')
                                'r' -> b.append('\r')
                                't' -> b.append('\t')
                                'u' -> {
                                    val hex = s.substring(i + 2, minOf(i + 6, s.length - 1))
                                    if (hex.length != 4 ||
                                        !hex.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }
                                    ) {
                                        throw PredicateSyntaxException(t.at + i, "a \\uXXXX escape")
                                    }
                                    b.append(hex.toInt(16).toChar())
                                    i += 4
                                }
                                else -> throw PredicateSyntaxException(t.at + i, "a JSON escape")
                            }
                            i += 2
                        }
                        c < ' ' -> throw PredicateSyntaxException(t.at + i, "no raw control character in a string")
                        else -> {
                            b.append(c)
                            i++
                        }
                    }
                }
                return b.toString()
            }
        }

        private fun numberOf(text: String): Value =
            if (text.any { it == '.' || it == 'e' || it == 'E' }) {
                Value.FloatV(
                    text.toDouble(),
                )
            } else {
                Value.IntV(BigInteger(text))
            }

        private fun valueOf(e: JsonElement): Value =
            when (e) {
                is JsonNull -> Value.Null
                is JsonPrimitive ->
                    when {
                        e.isString -> Value.Str(e.content)
                        e.content == "true" -> Value.Bool(true)
                        e.content == "false" -> Value.Bool(false)
                        else -> numberOf(e.content)
                    }
                is JsonObject, is JsonArray -> Value.Other
            }

        /** Python's `equal`: same JSON type, or both numbers (int/float exact); a boolean is not a number. */
        private fun equal(
            a: Value,
            b: Value,
        ): Boolean =
            when {
                a is Value.Str && b is Value.Str -> a.s == b.s
                a is Value.Bool && b is Value.Bool -> a.v == b.v
                a is Value.Null && b is Value.Null -> true
                isNumber(a) && isNumber(b) -> numberCompare(a, b) == 0
                else -> false
            }

        private fun order(
            a: Value,
            op: String,
            b: Value,
        ): Boolean {
            val c =
                when {
                    isNumber(a) && isNumber(b) -> numberCompare(a, b) ?: return false
                    a is Value.Str && b is Value.Str -> CODE_POINT_ORDER.compare(a.s, b.s)
                    else -> return false
                }
            return when (op) {
                "<" -> c < 0
                ">" -> c > 0
                "<=" -> c <= 0
                else -> c >= 0
            }
        }

        private fun isNumber(v: Value) = v is Value.IntV || v is Value.FloatV

        /** Python's exact int/float comparison: null when a NaN is involved (every comparison is then false). */
        private fun numberCompare(
            a: Value,
            b: Value,
        ): Int? {
            if (a is Value.IntV && b is Value.IntV) return a.v.compareTo(b.v)
            if (a is Value.FloatV && b is Value.FloatV) {
                val x = a.v
                val y = b.v
                return when {
                    x.isNaN() || y.isNaN() -> null
                    x < y -> -1
                    x > y -> 1
                    else -> 0
                }
            }
            val (i, f, flip) =
                if (a is Value.IntV) {
                    Triple(
                        a.v,
                        (b as Value.FloatV).v,
                        1,
                    )
                } else {
                    Triple((b as Value.IntV).v, (a as Value.FloatV).v, -1)
                }
            val c =
                when {
                    f.isNaN() -> return null
                    f == Double.POSITIVE_INFINITY -> -1
                    f == Double.NEGATIVE_INFINITY -> 1
                    else -> BigDecimal(i).compareTo(BigDecimal(f))
                }
            return c * flip
        }
    }
}
