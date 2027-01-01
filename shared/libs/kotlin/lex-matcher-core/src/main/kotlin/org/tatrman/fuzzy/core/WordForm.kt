// SPDX-License-Identifier: Apache-2.0
package org.tatrman.fuzzy.core

/**
 * One whitespace-separated word as an analyser reads it: its [lemma] (of every token of the word, joined by a space), and
 * what the lemma has lost of the word, in Universal Dependencies values, empty where the analyser says nothing. Of several
 * tokens the one that is not plain speaks for the word ([spokenFor]).
 *
 * **Why the lemma is not enough.** It is `doručený` for `nedoručených` and `vysoký` for `nejvyšší`: the opposite, and another
 * word. So two words have the same base form only when negation and degree are equal too ([baseForm]).
 *
 * **In doubt there is none.** A label without a base form is met as it is written; one with a wrong base form is met by its
 * opposite.
 */
data class WordForm(
    val word: String,
    val lemma: String,
    val polarity: String = "",
    val degree: String = "",
) {
    private val hasDigit: Boolean get() = word.any { it.isDigit() }

    /** The word without the brackets, quotes and sentence marks around it. */
    private val core: String
        get() = word.trimStart { it in BRACKETS }.trimEnd { it in BRACKETS || it in SENTENCE_MARKS }

    /** A dash or a slash that stands by itself. */
    private val isJoint: Boolean get() = core.isNotEmpty() && core.all { it in JOINTS }

    /** What is compared; null when that is not known, and empty for a mark of the sentence. */
    private val key: String?
        get() {
            if (hasDigit) return TextNormalizer.fold(word)
            if (core.isEmpty()) return ""
            val parts = core.split(*JOINTS)
            // `A+`, `<`, `C++`: the sign is what the word says
            if (parts.any { part -> part.isEmpty() || !part.all { it.isLetter() } }) return TextNormalizer.fold(word)
            val lemmas = lemma.split(NO_LETTER).filter { it.isNotEmpty() }
            if (lemmas.size != parts.size) return null
            return if (parts.size == 1) single(parts.single(), lemmas.single()) else joined(parts, lemmas)
        }

    private fun single(
        part: String,
        base: String,
    ): String {
        val negated = polarity != PLAIN && gained(NEGATION, part, base)
        val degreeMark =
            when {
                degree == PLAIN -> ""
                degree.isNotEmpty() -> "^$degree"
                gained(SUPERLATIVE, part, base) -> "^Sup"
                else -> ""
            }
        return (if (negated) NEGATION else "") + TextNormalizer.fold(base) + degreeMark
    }

    /** `e-shop`: only of plain parts, for one polarity and one degree do not say which part they belong to. */
    private fun joined(
        parts: List<String>,
        lemmas: List<String>,
    ): String? {
        if (listOf(polarity, degree).any { it.isNotEmpty() && it != PLAIN }) return null
        for ((part, base) in parts.zip(lemmas)) {
            for (prefix in listOf(NEGATION, SUPERLATIVE)) {
                if (gained(prefix, part, base) || part.equals(prefix, ignoreCase = true)) return null
            }
        }
        return lemmas.joinToString("") { TextNormalizer.fold(it) }
    }

    companion object {
        private const val PLAIN = "Pos"
        private const val NEGATION = "ne"
        private const val SUPERLATIVE = "nej"
        private const val BRACKETS = "()[]{}\"'„“”‚‘’»«›‹"
        private const val SENTENCE_MARKS = ".,;:!?…"
        private val JOINTS = charArrayOf('-', '‐', '‑', '–', '—', '/')
        private val NO_LETTER = Regex("""[^\p{L}\p{M}]+""")

        /**
         * The one value of a word's tokens, for [polarity] and for [degree]: the first that is not plain, so that a
         * negation or a comparison in any of them is seen.
         */
        fun spokenFor(values: List<String>): String =
            values.firstOrNull { it.isNotEmpty() && it != PLAIN } ?: values.firstOrNull { it.isNotEmpty() }.orEmpty()

        /**
         * The base form of [words], word by word in their order. Null when one of them is not known: a phrase that is known
         * in part is not known. A dash or a slash of its own is dropped between two words; beside a number or at an end it
         * may be a minus or a range, and then nothing is known.
         */
        fun baseForm(words: List<WordForm>): List<String>? {
            val keys = mutableListOf<String>()
            for ((i, word) in words.withIndex()) {
                if (word.isJoint && !word.hasDigit) {
                    val beside = listOf(words.getOrNull(i - 1), words.getOrNull(i + 1))
                    if (beside.any { it == null || it.hasDigit }) return null
                    continue
                }
                val key = word.key ?: return null
                if (key.isNotEmpty()) keys += key
            }
            return keys.ifEmpty { null }
        }

        /** Whether [word] has one more [prefix] than its lemma: `nenemocný` has gained one over `nemocný`. */
        private fun gained(
            prefix: String,
            word: String,
            lemma: String,
        ): Boolean = leading(prefix, word) > leading(prefix, lemma)

        private fun leading(
            prefix: String,
            text: String,
        ): Int =
            text
                .lowercase()
                .windowedSequence(prefix.length, prefix.length)
                .takeWhile { it == prefix }
                .count()
    }
}
