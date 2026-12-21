// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

/**
 * One retrieval candidate before fusion: a chunk ([chunk] set) or a compiled page ([pageId] set, [chunk] null), with
 * its raw signal per plane.
 *  - [graph]: 1/d for the least hop count d the walk reached it at (its unit's, for a chunk), 0 when not reached.
 *  - [conceptHit]: reached in ONE hop from a concept the call named — a unit that MENTIONS it, a page ABOUT it.
 *  - [corroboration]: the best specificity / d of a HUB concept (below the floor) that reached it. It is no route in:
 *    fusion takes it times the candidate's own recall relevance, so it reorders what recall found and adds nothing.
 *  - [vector]: the cosine of its own vector to the query's, 0 without one.
 *  - [keyword]: its unit's (or page's) `ts_rank_cd`-like score, 0 when no keyword hit; [keywordShare] in (0, 1] is
 *    this chunk's share of it (the chunk holding most of the query's words gets it whole).
 */
data class Candidate(
    val chunk: ResolvedChunk?,
    val pageId: Long?,
    val text: String,
    val graph: Double = 0.0,
    val conceptHit: Boolean = false,
    val vector: Double = 0.0,
    val keyword: Double = 0.0,
    val keywordShare: Double = 1.0,
    val title: String = "",
    val corroboration: Double = 0.0,
) {
    val unitId: Long? get() = chunk?.unitId
}

/** A fused candidate: its rank score, how it surfaced, and its absolute recall relevance (grounding). */
data class Fused(
    val candidate: Candidate,
    val score: Double,
    val lead: RetrievalLead,
)

data class FusionResult(
    val ranked: List<Fused>,
    val grounded: Boolean,
)

data class FusionConfig(
    val minScore: Double = 0.0,
)

/**
 * Graph-primary fusion at chunk grain: a candidate's score is
 * `weights.graph · g + weights.vector · vec + weights.keyword · kw`, with `vec = vector/maxVector` and
 * `kw = keyword · keywordShare / maxKeyword` — the recall planes max-normalized over the candidates so they combine on
 * one scale — and `g = max(graph, corroboration · max(vec, kw))`, already in [0, 1]: a hub concept lifts a candidate
 * as far as recall found it relevant. Each candidate is labelled by how it surfaced: `GRAPH` when the walk reached it,
 * else the larger recall plane (a corroborated candidate surfaced through recall).
 * Ties go to a candidate with a match of its own (a vector or keyword signal, or a named concept), then to the
 * graph-led one, then document order (ids). The first key reads the candidate's signals, not the label: a candidate
 * the walk reached that also matched the query is labelled `GRAPH` and still counts as a match, and so does a unit
 * mentioning a concept the call named; one reached only by the structural walk does not, so it can no longer take a
 * tied place from a match.
 *
 * Grounding is the RECALL signal plus the caller's concepts: a query grounds iff some candidate's ABSOLUTE vector or
 * keyword relevance clears `min-score`, or a unit mentions (a page is about) a concept the call named. Structural
 * siblings (reached through `CONTAINS`/`DERIVED_FROM` with no recall match) are context, never grounding — so a thin
 * match returns NO_GROUNDING (empty, no fabricated citations) rather than sibling noise.
 */
class HybridFusion(
    private val config: FusionConfig,
) {
    fun fuse(
        candidates: List<Candidate>,
        weights: RetrievalWeights,
    ): FusionResult {
        val grounded =
            candidates.any { c ->
                c.conceptHit || maxOf(c.vector, c.keyword).let { it > 0.0 && it >= config.minScore }
            }
        if (!grounded) return FusionResult(emptyList(), grounded = false)
        val vecMax = candidates.maxOfOrNull { it.vector } ?: 0.0
        val kwMax = candidates.maxOfOrNull { it.keyword * it.keywordShare } ?: 0.0
        val ranked =
            candidates
                .map { c ->
                    val vec = if (vecMax > 0) c.vector / vecMax else 0.0
                    val kw = if (kwMax > 0) c.keyword * c.keywordShare / kwMax else 0.0
                    val lead =
                        when {
                            c.graph > 0.0 -> RetrievalLead.GRAPH
                            vec >= kw -> RetrievalLead.VECTOR
                            else -> RetrievalLead.KEYWORD
                        }
                    val graph = maxOf(c.graph, c.corroboration * maxOf(vec, kw))
                    Fused(c, weights.graph * graph + weights.vector * vec + weights.keyword * kw, lead)
                }.sortedWith(
                    compareByDescending<Fused> { it.score }
                        .thenBy { if (it.candidate.hasOwnMatch()) 0 else 1 }
                        .thenBy { if (it.lead == RetrievalLead.GRAPH) 0 else 1 }
                        .thenBy { it.candidate.pageId ?: Long.MAX_VALUE }
                        .thenBy { it.candidate.chunk?.unitId ?: Long.MAX_VALUE }
                        .thenBy {
                            it.candidate.chunk
                                ?.span
                                ?.start ?: 0
                        }.thenBy { it.candidate.chunk?.chunkId ?: 0L },
                )
        return FusionResult(ranked, grounded = true)
    }

    companion object {
        /** A match of its own: a vector or keyword signal, or a mention of a concept the call named (one hop). */
        private fun Candidate.hasOwnMatch(): Boolean = vector > 0.0 || keyword * keywordShare > 0.0 || conceptHit

        private val TOKEN = Regex("[^\\p{L}\\p{N}]+")

        /** Lower-cased letter/digit runs — the keyword share's tokens. */
        fun tokens(text: String): Set<String> =
            text
                .lowercase()
                .split(TOKEN)
                .filter { it.isNotBlank() }
                .toSet()
    }
}
