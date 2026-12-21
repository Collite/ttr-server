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
 * planes, a recall match then the graph-led candidate winning ties, a chunk's share of its unit's keyword credit, grounding by recall or by a named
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

        "a tie goes to the match, not to a candidate the structural walk reached alone" {
            val r = fusion.fuse(listOf(cand(1, keyword = 1.0), cand(2, graph = 1.0)), even)
            r.ranked.map { it.score } shouldContainExactly listOf(1.0, 1.0)
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(1L, 2L)
            r.ranked.map { it.lead } shouldContainExactly listOf(RetrievalLead.KEYWORD, RetrievalLead.GRAPH)
        }

        "a tie between two matches still goes to the one the walk also reached" {
            // chunk 1: 0.75 by its vector alone · chunk 2: 0.5 from the walk + 0.25 by its vector, labelled GRAPH
            val r =
                fusion.fuse(
                    listOf(cand(1, vector = 0.75), cand(2, graph = 0.5, vector = 0.25), cand(3, vector = 1.0)),
                    even,
                )
            r.ranked.drop(1).map { it.score } shouldContainExactly listOf(0.75, 0.75)
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(3L, 2L, 1L)
        }

        "a vector match tied with passages the walk reached alone ranks first among them, whatever their ids" {
            // One passage matched by its vector, four reached only by the structural walk, at the same fused score: the
            // shape that pushed the matching passage out of a short answer. Their ids are lower on purpose.
            val best = cand(1, vector = 1.0)
            val match = cand(50, vector = 0.4)
            val neighbours = (2L..5L).map { cand(it, graph = 0.4) }
            val r = fusion.fuse(listOf(best, match) + neighbours, even)
            r.ranked.drop(1).map { it.score } shouldContainExactly List(5) { 0.4 }
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(1L, 50L, 2L, 3L, 4L, 5L)
        }

        "the order is total: any input order gives the same ranking" {
            val cands =
                listOf(
                    cand(7, graph = 0.5),
                    cand(3, keyword = 0.5),
                    cand(9, graph = 0.5, keyword = 0.5),
                    cand(4, vector = 1.0),
                    cand(5, graph = 0.5),
                    cand(8, keyword = 0.5),
                )
            val orders = listOf(cands, cands.reversed(), cands.sortedBy { (it.chunk!!.chunkId * 5) % 7 })
            val ranked = orders.map { o -> fusion.fuse(o, even).ranked.map { it.candidate.chunk!!.chunkId } }
            ranked.distinct().size shouldBe 1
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
            // both score 1.0; a named concept's unit counts as a match, so the graph-led one keeps the tie
            r.ranked.map { it.candidate.chunk!!.chunkId } shouldContainExactly listOf(2L, 1L)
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
