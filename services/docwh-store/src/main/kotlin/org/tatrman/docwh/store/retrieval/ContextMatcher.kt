// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import org.tatrman.docwh.store.corpus.UnitRecord
import org.tatrman.docwh.store.corpus.WordLemmaAlignment
import java.text.Normalizer

/** The question's written words and exact-span lemmas. A literal match takes precedence. */
internal class ContextMatcher(
    query: String,
    alignment: WordLemmaAlignment?,
) {
    private val written = mutableMapOf<String, String>()
    private val lemmas = mutableMapOf<String, String>()

    init {
        val nfc = Normalizer.normalize(query, Normalizer.Form.NFC)
        val words = WordLemmaAlignment.WORD.findAll(nfc).toList()
        val terms = writtenTerms(query, nfc, words)
        val slots = alignment?.takeIf { it.fits(nfc) }?.slots
        words.forEachIndexed { index, word ->
            val term = terms[index]
            written.putIfAbsent(UnicodeCaseFold.key(word.value), term)
            slots?.get(index)?.lemma?.let { lemmas.putIfAbsent(UnicodeCaseFold.key(it), term) }
        }
    }

    fun matches(unit: UnitRecord): List<ContextMatch> {
        if (written.isEmpty()) return emptyList()
        val text = Normalizer.normalize(unit.contentText, Normalizer.Form.NFC)
        val slots = if (lemmas.isEmpty()) null else unit.wordLemmaAlignment?.slots
        return buildList {
            var previousCharEnd = 0
            var previousEnd = 0
            for ((index, word) in WordLemmaAlignment.WORD.findAll(text).withIndex()) {
                val start = previousEnd + text.codePointCount(previousCharEnd, word.range.first)
                previousCharEnd = word.range.last + 1
                val end = start + text.codePointCount(word.range.first, previousCharEnd)
                previousEnd = end
                val term =
                    written[UnicodeCaseFold.key(word.value)]
                        ?: slots?.get(index)?.lemma?.let { lemmas[UnicodeCaseFold.key(it)] }
                if (term != null) {
                    add(ContextMatch(unit.id, start, end, term))
                    if (size == MAX_MATCHES) break
                }
            }
        }
    }

    companion object {
        private const val MAX_MATCHES = 64

        private fun writtenTerms(
            raw: String,
            nfc: String,
            words: List<MatchResult>,
        ): List<String> {
            if (raw == nfc || words.isEmpty()) return words.map { it.value }

            // Canonical reordering preserves the relative order of occurrences of the same decomposed code point.
            val sources = HashMap<Int, ArrayDeque<Int>>()
            var rawOffset = 0
            while (rawOffset < raw.length) {
                val start = rawOffset
                rawOffset = decomposeAt(raw, start) { sources.getOrPut(it) { ArrayDeque() }.addLast(start) }
            }

            var nfcOffset = 0

            fun consumeUntil(
                end: Int,
                record: (Int) -> Unit,
            ) {
                while (nfcOffset < end) {
                    nfcOffset = decomposeAt(nfc, nfcOffset) { record(sources.getValue(it).removeFirst()) }
                }
            }

            return words.map { word ->
                consumeUntil(word.range.first) { }
                val offsets = sortedSetOf<Int>()
                consumeUntil(word.range.last + 1) { offsets.add(it) }
                buildString { offsets.forEach { appendCodePoint(raw.codePointAt(it)) } }
            }
        }

        private fun decomposeAt(
            text: String,
            start: Int,
            consume: (Int) -> Unit,
        ): Int {
            val end = start + Character.charCount(text.codePointAt(start))
            Normalizer.normalize(text.substring(start, end), Normalizer.Form.NFD).codePoints().forEach { consume(it) }
            return end
        }
    }
}

/** Unicode 15 canonical caseless matching, using the default full case folding table for JDK 21's Unicode version. */
private object UnicodeCaseFold {
    private val mappings by lazy {
        checkNotNull(javaClass.getResourceAsStream("/unicode/case-folding-15.0.0.txt"))
            .bufferedReader()
            .useLines { lines ->
                lines.filterNot { it.isBlank() || it.startsWith('#') }.associate { row ->
                    val (source, mapping) = row.split(';', limit = 2)
                    source.toInt(16) to buildString { mapping.split(' ').forEach { appendCodePoint(it.toInt(16)) } }
                }
            }
    }

    fun key(text: String): String {
        if (text.all { it <= '\u007f' }) return text.lowercase()
        val folds = mappings
        val source = Normalizer.normalize(text, Normalizer.Form.NFD)
        val folded =
            buildString {
                source.codePoints().forEach { codePoint ->
                    val mapping = folds[codePoint]
                    if (mapping == null) appendCodePoint(codePoint) else append(mapping)
                }
            }
        return Normalizer.normalize(folded, Normalizer.Form.NFD)
    }
}
