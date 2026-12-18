// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.v1.Annotation
import org.tatrman.docwh.store.v1.Span
import kotlin.random.Random

/**
 * The indexed [TextAligner] and [BundleAnchor] against the linear scans they replaced, replayed on
 * random documents: the same offsets, the same spans, for every case. The old code is kept here verbatim as the oracle.
 */
class AlignerReplaySpec :
    StringSpec({
        fun oldIndexOf(
            raw: IntArray,
            text: IntArray,
            from: Int,
            to: Int,
            cursor: Int,
        ): Int {
            val n = to - from
            var p = cursor
            while (p + n <= raw.size) {
                var k = 0
                while (k < n && raw[p + k] == text[from + k]) k++
                if (k == n) return p
                p++
            }
            return -1
        }

        fun oldAlign(
            raw: IntArray,
            sections: List<IntArray>,
        ): List<IntArray> {
            var cursor = 0
            return sections.map { text ->
                val out = IntArray(text.size) { -1 }
                var i = 0
                while (i < text.size) {
                    if (Character.isWhitespace(text[i])) {
                        i++
                        continue
                    }
                    var j = i
                    while (j < text.size && !Character.isWhitespace(text[j])) j++
                    val at = oldIndexOf(raw, text, i, j, cursor)
                    if (at >= 0) {
                        for (k in i until j) out[k] = at + (k - i)
                        cursor = at + (j - i)
                    }
                    i = j
                }
                out
            }
        }

        fun oldSpans(
            offsets: List<IntArray>,
            start: Int,
            end: Int,
        ): List<Triple<Int, Int, Int>> =
            offsets.indices.mapNotNull { k ->
                val hits = offsets[k].indices.filter { i -> offsets[k][i] >= start && offsets[k][i] < end }
                if (hits.isEmpty()) null else Triple(k, hits.first(), hits.last() + 1)
            }

        /** A raw text of words (some repeated, some with an "entity" the parser decodes) and its sections. */
        fun document(r: Random): Pair<String, List<String>> {
            val vocabulary = listOf("a", "ab", "b", "abc", "č", "R&D", "x", "yy", "a&b", "😀", "ab😀")
            val words = List(r.nextInt(1, 120)) { vocabulary[r.nextInt(vocabulary.size)] }
            val raw = words.joinToString("") { (if (r.nextInt(5) == 0) "<p>\n" else " ") + it.replace("&", "&amp;") }
            val sections = mutableListOf<String>()
            var i = 0
            while (i < words.size) {
                val n = r.nextInt(1, 12)
                sections += words.subList(i, minOf(words.size, i + n)).filter { r.nextInt(8) != 0 }.joinToString(" ")
                i += n
            }
            return raw to sections
        }

        "the indexed aligner gives the linear scan's offsets on 2,000 random documents" {
            val r = Random(192)
            repeat(2_000) {
                val (raw, sections) = document(r)
                val rawCp = raw.codePoints().toArray()
                val texts = sections.map { it.codePoints().toArray() }
                TextAligner.align(rawCp, texts).map { it.toList() } shouldBe oldAlign(rawCp, texts).map { it.toList() }
            }
        }

        "the indexed re-anchoring gives the linear scan's spans on 2,000 random documents" {
            val r = Random(1920)
            repeat(2_000) {
                val (raw, sections) = document(r)
                val rawCp = raw.codePoints().toArray()
                val offsets = TextAligner.align(rawCp, sections.map { it.codePoints().toArray() })
                val ids = offsets.indices.map { 100L + it }
                val spans =
                    List(r.nextInt(1, 6)) {
                        val start = r.nextInt(0, maxOf(1, rawCp.size))
                        start to (start + r.nextInt(1, 40))
                    }
                val bundle =
                    spans.map { (s, e) ->
                        Annotation
                            .newBuilder()
                            .setType("Import.x")
                            .setProducer("import:x@1")
                            .addSpans(
                                Span
                                    .newBuilder()
                                    .setUnitId(-1)
                                    .setStart(s)
                                    .setEnd(e),
                            ).build()
                    }
                val anchored = BundleAnchor.anchor(bundle, offsets, ids, 1L, "split")
                val expected =
                    spans.mapNotNull { (s, e) ->
                        oldSpans(offsets, s, e).takeIf { it.isNotEmpty() }?.map { (k, a, b) -> Triple(ids[k], a, b) }
                    }
                anchored.annotations.map { a -> a.spans.map { Triple(it.unitId, it.start, it.end) } } shouldBe expected
                anchored.verdicts.size shouldBe spans.count { (s, e) -> oldSpans(offsets, s, e).isEmpty() }
            }
        }
    })
