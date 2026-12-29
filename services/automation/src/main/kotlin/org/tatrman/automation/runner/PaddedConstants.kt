// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

/**
 * The constants of a compiled statement. Texts are loaded and bound without the blanks at their end ([unpadded]), so none
 * would ever be equal to a constant that has them, and nobody would be told.
 */
internal object PaddedConstants {
    private const val LITERAL = '\''
    private val EQUALITIES = setOf("=", "==", "<>", "!=")

    /** Of a constant [text] is what it stands for, without its quotes. */
    private class Token(
        val text: String,
        val literal: Boolean = false,
    )

    /** The first constant with a blank at its end that [sql] compares for being equal; null when there is none. */
    fun first(sql: String): String? {
        val tokens = tokens(sql)
        // For each open bracket, whether it is the list of an IN.
        val lists = ArrayDeque<Boolean>()
        tokens.forEachIndexed { i, token ->
            val before = tokens.getOrNull(i - 1)?.takeUnless { it.literal }?.text
            val after = tokens.getOrNull(i + 1)?.takeUnless { it.literal }?.text
            when {
                token.literal -> {
                    val compared =
                        (before in EQUALITIES && after != "||") ||
                            (after in EQUALITIES && before != "||") ||
                            (lists.lastOrNull() == true && before in setOf("(", ",") && after in setOf(")", ","))
                    if (compared && token.text.endsWith(' ')) return token.text
                }
                token.text == "(" -> lists.addLast(before.equals("IN", ignoreCase = true))
                token.text == ")" -> lists.removeLastOrNull()
            }
        }
        return null
    }

    private fun tokens(sql: String): List<Token> =
        buildList {
            var i = 0
            while (i < sql.length) {
                val c = sql[i]
                val from = i
                when {
                    c.isWhitespace() -> i++
                    sql.startsWith("--", i) -> i = sql.indexOf('\n', i).takeIf { it >= 0 } ?: sql.length
                    sql.startsWith("/*", i) -> i = sql.indexOf("*/", i).takeIf { it >= 0 }?.plus(2) ?: sql.length
                    c == LITERAL || c == '"' -> {
                        i = quoted(sql, i)
                        val inside = sql.substring(from + 1, maxOf(from + 1, i - 1))
                        add(Token(if (c == LITERAL) inside.replace("''", "'") else "\"$inside\"", c == LITERAL))
                    }
                    c.isLetterOrDigit() || c == '_' -> {
                        while (i < sql.length && (sql[i].isLetterOrDigit() || sql[i] == '_')) i++
                        add(Token(sql.substring(from, i)))
                    }
                    else -> {
                        i += if (TWO.any { sql.startsWith(it, i) }) 2 else 1
                        add(Token(sql.substring(from, i)))
                    }
                }
            }
        }

    /** Where the text that is quoted from [start] on ends; a quote inside it is written twice. */
    private fun quoted(
        sql: String,
        start: Int,
    ): Int {
        var i = start + 1
        while (i < sql.length) {
            if (sql[i++] == sql[start]) {
                if (i < sql.length && sql[i] == sql[start]) i++ else break
            }
        }
        return i
    }

    private val TWO = setOf("==", "<>", "!=", "<=", ">=", "||")
}

/** What is said of a [constant] that [PaddedConstants] finds. */
internal fun padded(constant: String) =
    "compares a text with '$constant', which has blanks at its end. This is refused, for no text that was read " +
        "has them: write it without them"
