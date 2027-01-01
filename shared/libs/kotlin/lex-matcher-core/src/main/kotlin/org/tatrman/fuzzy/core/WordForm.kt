// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.core

/**
 * One whitespace-separated word as an analyser reads it: its [lemma] (of every token of the word, joined by a space), and
 * what the lemma has lost of the word, in Universal Dependencies values, empty where the analyser says nothing.
 *
 * **Why the lemma is not enough.** It is `doručený` for `nedoručených` and `vysoký` for `nejvyšší`: the opposite, and another
 * word. So two words have the same base form only when negation and degree are equal too ([baseForm]).
 */
data class WordForm(
    val word: String,
    val lemma: String,
    val polarity: String = "",
    val degree: String = "",
) {
    /** What is compared; null without a lemma, and empty for a word with neither a letter nor a digit (`/`). */
    private val key: String?
        get() {
            val base = lettersOf(lemma)
            if (lettersOf(word).isEmpty()) return ""
            if (base.isEmpty()) return null
            val negated = polarity != POSITIVE && gained(NEGATION)
            val degreeMark =
                when {
                    degree == POSITIVE -> ""
                    degree.isNotEmpty() -> "^$degree"
                    gained(SUPERLATIVE) -> "^Sup"
                    else -> ""
                }
            return (if (negated) NEGATION else "") + base + degreeMark
        }

    /** Whether the word has one more [prefix] than its lemma: `nenemocný` has gained one over `nemocný`. */
    private fun gained(prefix: String): Boolean = leading(prefix, word) > leading(prefix, lemma)

    private fun leading(
        prefix: String,
        text: String,
    ): Int =
        text
            .lowercase()
            .windowedSequence(prefix.length, prefix.length)
            .takeWhile { it == prefix }
            .count()

    companion object {
        private const val POSITIVE = "Pos"
        private const val NEGATION = "ne"
        private const val SUPERLATIVE = "nej"

        private fun lettersOf(text: String): String = TextNormalizer.fold(text).filter { it.isLetterOrDigit() }

        /**
         * The base form of [words], word by word in their order. Null when one of them has no lemma: a phrase that is
         * known in part is not known.
         */
        fun baseForm(words: List<WordForm>): List<String>? {
            val keys = words.map { it.key ?: return null }.filter { it.isNotEmpty() }
            return keys.ifEmpty { null }
        }
    }
}
