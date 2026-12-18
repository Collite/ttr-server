// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.kinds

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.docwh.pipeline.clients.StoreAnnotation
import org.tatrman.docwh.pipeline.clients.StoreSpan
import org.tatrman.docwh.store.v1.Annotation

/**
 * Where each section's text came from in the raw document, for the formats whose cutter does not know it (HTML,
 * Markdown, text): every whitespace-delimited token of a section is looked up in the raw text, in order, from where
 * the previous token matched — the parsers keep words verbatim and only change the whitespace and the markup between
 * them. A token the raw text does not hold verbatim (an HTML entity, a PDF's binary) maps nowhere (-1), as does the
 * whitespace between tokens. Sections are aligned in document order on one cursor.
 *
 * The search is exact (the first match at or after the cursor) and indexed: the raw text's positions by code point,
 * so a lookup visits only the positions starting with the token's first code point; a token that missed from some
 * cursor misses from every later one, so a repeated unmatched token (an entity's every occurrence) is not searched
 * again. The search is not windowed: a large stripped region (an inline script, a base64 image)
 * would otherwise lose every token after it.
 */
object TextAligner {
    fun align(
        raw: IntArray,
        sections: List<IntArray>,
    ): List<IntArray> {
        val positions = positionsByCodePoint(raw)
        val missedFrom = HashMap<String, Int>() // token → the earliest cursor it missed from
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
                val token = String(text, i, j - i)
                val missed = missedFrom[token]
                val at = if (missed != null && missed <= cursor) -1 else indexOf(raw, positions, text, i, j, cursor)
                if (at < 0 && (missed == null || cursor < missed)) missedFrom[token] = cursor
                if (at >= 0) {
                    for (k in i until j) out[k] = at + (k - i)
                    cursor = at + (j - i)
                }
                i = j
            }
            out
        }
    }

    private fun positionsByCodePoint(raw: IntArray): Map<Int, IntArray> {
        val counts = HashMap<Int, Int>()
        for (c in raw) counts[c] = (counts[c] ?: 0) + 1
        val out = counts.mapValuesTo(HashMap()) { IntArray(it.value) }
        val filled = HashMap<Int, Int>()
        for ((p, c) in raw.withIndex()) {
            val k = filled[c] ?: 0
            out.getValue(c)[k] = p
            filled[c] = k + 1
        }
        return out
    }

    /** The first position at or after [cursor] where `text[from, to)` occurs in [raw], or -1. */
    private fun indexOf(
        raw: IntArray,
        positions: Map<Int, IntArray>,
        text: IntArray,
        from: Int,
        to: Int,
        cursor: Int,
    ): Int {
        val n = to - from
        val starts = positions[text[from]] ?: return -1
        var i = lowerBound(starts, cursor)
        while (i < starts.size && starts[i] + n <= raw.size) {
            val p = starts[i]
            var k = 1
            while (k < n && raw[p + k] == text[from + k]) k++
            if (k == n) return p
            i++
        }
        return -1
    }
}

/** The first index of [sorted] whose value is ≥ [key] ([sorted]`.size` when none is). */
internal fun lowerBound(
    sorted: IntArray,
    key: Int,
): Int {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid] < key) lo = mid + 1 else hi = mid
    }
    return lo
}

/** One section's offset table, sorted by raw offset: the section code points a raw span covers, by binary search. */
private class SectionIndex(
    offsets: IntArray,
) {
    private val raw: IntArray
    private val at: IntArray

    init {
        val matched = offsets.indices.filter { offsets[it] >= 0 }.sortedBy { offsets[it] }
        raw = IntArray(matched.size) { offsets[matched[it]] }
        at = IntArray(matched.size) { matched[it] }
    }

    /** `[first, last + 1)` of the section's code points whose raw offset is in `[start, end)`, or null. */
    fun covered(
        start: Int,
        end: Int,
    ): Pair<Int, Int>? {
        val lo = lowerBound(raw, start)
        val hi = lowerBound(raw, end)
        if (lo >= hi) return null
        var first = Int.MAX_VALUE
        var last = -1
        for (i in lo until hi) {
            first = minOf(first, at[i])
            last = maxOf(last, at[i])
        }
        return first to last + 1
    }
}

/** The connector's bundle on the unit tree: the annotations to stage, and a `Verdict` per span that maps nowhere. */
class AnchoredBundle(
    val annotations: List<StoreAnnotation>,
    val verdicts: List<StoreAnnotation>,
)

/**
 * Re-anchors the initial bundle: a span `{unitId: -1, start, end}` over the raw text becomes
 * `{unitId, start, end}` in code points of the section's NFC text, through the cut's offset table ([offsets]: per
 * section, per code point, its raw code point). A span crossing a section boundary becomes one span per section it
 * touches, of the one annotation; the annotation hangs on its first span's unit. A span that maps nowhere becomes a
 * `Verdict{rule: "bundle_anchor", ok: false}` on the DOCUMENT unit, and an annotation none of whose spans maps is not
 * staged. A unit-level fact (no spans) attaches to the DOCUMENT unit. Producer, type and payload are kept as sent.
 */
object BundleAnchor {
    const val RULE = "bundle_anchor"

    fun anchor(
        bundle: List<Annotation>,
        offsets: List<IntArray>,
        sectionUnitIds: List<Long>,
        documentUnitId: Long,
        verdictProducer: String,
    ): AnchoredBundle {
        require(offsets.size == sectionUnitIds.size) { "one offset table per section" }
        val index = offsets.map(::SectionIndex)
        val kept = mutableListOf<StoreAnnotation>()
        val verdicts = mutableListOf<StoreAnnotation>()
        for (a in bundle) {
            if (a.spansCount == 0) {
                kept += a.toStore(documentUnitId, emptyList())
                continue
            }
            val spans = mutableListOf<StoreSpan>()
            for (s in a.spansList) {
                val mapped =
                    index.indices.mapNotNull { k ->
                        index[k].covered(s.start, s.end)?.let { (first, end) ->
                            StoreSpan(sectionUnitIds[k], first, end)
                        }
                    }
                if (mapped.isEmpty()) {
                    verdicts += verdict(a, s.start, s.end, documentUnitId, verdictProducer)
                } else {
                    spans += mapped
                }
            }
            if (spans.isNotEmpty()) kept += a.toStore(spans.first().unitId, spans)
        }
        return AnchoredBundle(kept, verdicts)
    }

    private fun Annotation.toStore(
        unitId: Long,
        spans: List<StoreSpan>,
    ) = StoreAnnotation(
        unitId = unitId,
        spans = spans,
        type = type,
        payloadJson = payloadJson,
        producer = producer,
        producerVersion = producerVersion,
        derivedFrom = derivedFromList,
        confidence = if (hasConfidence()) confidence else null,
    )

    private fun verdict(
        a: Annotation,
        start: Int,
        end: Int,
        documentUnitId: Long,
        producer: String,
    ) = StoreAnnotation(
        unitId = documentUnitId,
        type = "Verdict",
        payloadJson =
            buildJsonObject {
                put("rule", RULE)
                put("ok", false)
                put("message", "${a.type} from ${a.producer}: raw span [$start, $end) maps to no section")
            }.toString(),
        producer = producer,
    )
}
