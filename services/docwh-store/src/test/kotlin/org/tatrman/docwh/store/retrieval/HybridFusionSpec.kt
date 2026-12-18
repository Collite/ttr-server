// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.tatrman.docwh.store.corpus.SpanRecord

/**
 * Fusion at chunk grain: the profile's weights over the graph signal and the max-normalized recall
 * planes, graph-led winning ties, a chunk's share of its unit's keyword credit, grounding by recall or by a named
 * concept, and a hub concept's corroboration.
 */
class HybridFusionSpec :
    StringSpec({
        fun chunk(
            id: Long,
            unitId: Long = id,
            start: Int = 0,
            text: String = "",
        ) = ResolvedChunk(id, unitId, 1, SpanRecord(unitId, start, start + 10), text, "chunk-recursive")

        fun cand(
            id: Long,
            graph: Double = 0.0,
            vector: Double = 0.0,
            keyword: Double = 0.0,
            share: Double = 1.0,
            conceptHit: Boolean = false,
            unitId: Long = id,
            corroboration: Double = 0.0,
        ) = Candidate(
            chunk(id, unitId),
            null,
            "",
            graph,
            conceptHit,
            vector,
            keyword,
            share,
            corroboration = corroboration,
        )

        val even = RetrievalWeights(1.0, 1.0, 1.0)
        val fusion = HybridFusion(FusionConfig(minScore = 0.0))

        "the graph leads — a graph-reached chunk with the same recall ranks above a recall-only one" {
            val r = fusion.fuse(listOf(cand(1, keyword = 0.5), cand(2, graph = 1.0, keyword = 0.5)), even)
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(2L, 1L)
            r.ranked.map { it.lead } shouldContainExactly listOf(RetrievalLead.GRAPH, RetrievalLead.KEYWORD)
        }

        "the profile's weights decide — graph weight 0 leaves the keyword hit first" {
            val r = fusion.fuse(listOf(cand(1, keyword = 0.5), cand(2, graph = 1.0)), RetrievalWeights(0.0, 1.0, 1.0))
            r.ranked
                .first()
                .candidate.chunk!!
                .chunkId shouldBe 1L
        }

        "recall planes are max-normalized: a tsrank of 0.1 and a cosine of 0.9 weigh the same, each its plane's best" {
            val r = fusion.fuse(listOf(cand(1, keyword = 0.1), cand(2, vector = 0.9)), even)
            r.ranked.map { it.score } shouldContainExactly listOf(1.0, 1.0)
            r.ranked.map { it.lead } shouldContainExactly listOf(RetrievalLead.KEYWORD, RetrievalLead.VECTOR)
        }

        "a tie goes to the graph-led candidate" {
            val r = fusion.fuse(listOf(cand(1, keyword = 1.0), cand(2, graph = 1.0)), even)
            r.ranked.first().lead shouldBe RetrievalLead.GRAPH
        }

        "of one section's chunks, the one holding the query's words gets the keyword credit whole" {
            val r =
                fusion.fuse(
                    listOf(cand(1, keyword = 1.0, share = 0.5, unitId = 9), cand(2, keyword = 1.0, unitId = 9)),
                    even,
                )
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(2L, 1L)
            r.ranked.map { it.score } shouldContainExactly listOf(1.0, 0.5)
        }

        "below min-score → NO_GROUNDING (empty, no fabricated citations); structural siblings never ground" {
            val strict = HybridFusion(FusionConfig(minScore = 0.6))
            val r = strict.fuse(listOf(cand(1, keyword = 0.5), cand(2, graph = 1.0)), even)
            r.grounded shouldBe false
            r.ranked.shouldBeEmpty()
        }

        "a unit mentioning a concept the call named grounds even below min-score" {
            val strict = HybridFusion(FusionConfig(minScore = 0.6))
            val r = strict.fuse(listOf(cand(1, keyword = 0.5), cand(2, graph = 1.0, conceptHit = true)), even)
            r.grounded shouldBe true
            r.ranked
                .first()
                .candidate.chunk!!
                .chunkId shouldBe 2L
        }

        "a hub concept corroborates by recall relevance: half the recall, half its signal; no recall, nothing" {
            val r =
                fusion.fuse(
                    listOf(
                        cand(1, keyword = 1.0),
                        cand(2, keyword = 0.5, corroboration = 0.6),
                        cand(3, corroboration = 0.6),
                    ),
                    even,
                )
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(1L, 2L, 3L)
            r.ranked.map { it.score }.zip(listOf(1.0, 0.8, 0.0)).forEach { (got, want) ->
                got shouldBe
                    (want plusOrMinus 1e-9)
            }
            // corroborated, not reached: it surfaced through recall
            r.ranked[1].lead shouldBe RetrievalLead.KEYWORD
        }

        "corroboration never lowers the walk's own signal: the larger of the two counts" {
            val r = fusion.fuse(listOf(cand(1, graph = 0.5, keyword = 1.0, corroboration = 0.3)), even)
            r.ranked.single().score shouldBe (1.5 plusOrMinus 1e-9)
        }

        "a page is a candidate like a chunk" {
            val page = Candidate(null, 77, "page text", graph = 1.0, vector = 0.8)
            val r = fusion.fuse(listOf(cand(1, vector = 0.8), page), even)
            r.ranked
                .first()
                .candidate.pageId shouldBe 77L
        }
    })
