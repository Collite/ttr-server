// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.retrieval.KeywordRecall
import org.tatrman.docwh.store.retrieval.VectorRecall
import org.tatrman.docwh.store.service.ContextService
import org.tatrman.docwh.store.tx.Transactor

data class PlaneStat(
    val plane: String,
    val candidates: Int,
    val latencyMs: Long,
)

/**
 * A per-plane retrieval benchmark report (metrics:
 * `docwh_store_retrieval_candidates{plane}`, `docwh_store_graph_walk_depth`). It
 * measures candidate counts + latency per plane on a reference mart; the numbers
 * feed the `cost_hints` on the `library.*` manifests.
 */
data class BenchmarkReport(
    val query: String,
    val notebookId: String,
    val planes: List<PlaneStat>,
    val graphWalkDepth: Int,
    /** The graph plane the walk ran on (compare the arms in [GraphArmBenchmark]). */
    val graphArm: GraphArm,
) {
    fun candidatesFor(plane: String): Int = planes.firstOrNull { it.plane == plane }?.candidates ?: 0
}

/**
 * Harness for the retrieval benchmark (`bench/`). NOT a JMH micro-benchmark — a
 * wall-clock count of candidates per plane on a mart, run on the integration
 * reference corpus to produce the `cost_hints` numbers. Uses an injected clock
 * so the unit spec is deterministic (no `Date.now()` in the hot path).
 */
class RetrievalBenchmark(
    private val keywordRecall: KeywordRecall,
    private val vectorRecall: VectorRecall,
    private val graph: GraphPort,
    private val relational: RelationalPort,
    private val notebooks: NotebookPort,
    private val transactor: Transactor,
    private val clockMs: () -> Long,
    /** The arm [graph] runs on — `CorpusStores.graphArm`, never assumed. */
    private val graphArm: GraphArm,
) {
    suspend fun run(
        notebookId: String,
        query: String,
        k: Int = 8,
        graphHops: Int = 2,
    ): BenchmarkReport {
        val (allowed, pages) =
            transactor.read {
                notebooks.memberSourceIds(notebookId) to
                    notebooks.memberPageIds(notebookId)
            }
        val planes = mutableListOf<PlaneStat>()

        val (keywordHits, kwMs) = timed { keywordRecall.recall(query, k, allowed, pages, includePages = true) }
        planes += PlaneStat("keyword", keywordHits.units.size + keywordHits.pages.size, kwMs)

        val (vectorHits, vecMs) =
            timed { vectorRecall.recall(query, k, NodeVectorRecord.KINDS, allowed, pages, producers = null) }
        planes += PlaneStat("vector", vectorHits.hits.size, vecMs)

        // the structural expansion getContext runs from the recall hits (ContextService.STRUCTURAL_EDGES)
        val seeds =
            (keywordHits.units.map { it.partId } + vectorHits.hits.mapNotNull { it.unitId })
                .distinct()
                .map { GraphNodeRef(GraphNodeRef.UNIT, it) }
        val (walked, graphMs) =
            timed {
                transactor.read {
                    graph
                        .walk(
                            seeds,
                            ContextService.STRUCTURAL_EDGES,
                            graphHops,
                            relational.unitIdsOfSources(allowed),
                            pages,
                        ).filter { it.kind == GraphNodeRef.UNIT }
                }
            }
        planes += PlaneStat("graph", walked.size, graphMs)

        return BenchmarkReport(query, notebookId, planes, graphWalkDepth = graphHops, graphArm = graphArm)
    }

    private suspend fun <T> timed(block: suspend () -> T): Pair<T, Long> {
        val t0 = clockMs()
        val result = block()
        return result to (clockMs() - t0)
    }
}
