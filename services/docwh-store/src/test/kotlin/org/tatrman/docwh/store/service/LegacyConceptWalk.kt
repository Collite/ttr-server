// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.TEST_PROFILE
import org.tatrman.docwh.store.TestCorpus
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.retrieval.ConceptSignal
import org.tatrman.docwh.store.retrieval.ProfileOverrides
import org.tatrman.docwh.store.retrieval.RetrievalProfile
import org.tatrman.docwh.store.retrieval.SignalCorroboration
import org.tatrman.docwh.store.retrieval.SignalNode

/** Pre-G4 concept walk, kept in tests to compare the graph doors and the fixed retrieval benchmark. */
internal class LegacyConceptWalk(
    private val corpus: TestCorpus,
    private val defaultProfile: RetrievalProfile = TEST_PROFILE,
) {
    private val graph = corpus.graph
    private val edges =
        setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM, GraphEdgeKind.CONTAINS)
    private val candidateKinds = setOf(GraphNodeRef.UNIT, GraphNodeRef.PAGE)

    fun signal(
        query: ContextQuery,
        floor: Double = ContextService.DEFAULT_CONCEPT_FLOOR,
    ): ConceptSignal =
        corpus.tx.read {
            val mart = corpus.notebooks.get(query.notebookId) ?: return@read ConceptSignal.NONE
            val profile =
                RetrievalProfile.resolve(
                    defaultProfile,
                    ProfileOverrides.parse(mart.retrievalProfile),
                    query.profile?.validated(),
                    query.includePages?.let { ProfileOverrides(includePages = it) },
                )
            val units = corpus.relational.unitIdsOfSources(corpus.notebooks.memberSourceIds(mart.id))
            val pages = if (profile.includePages) corpus.notebooks.memberPageIds(mart.id) else emptySet()
            computeSignal(query.conceptIds, profile.graphHops, units, pages, floor)
        }

    private fun computeSignal(
        conceptIds: List<String>,
        graphHops: Int,
        martUnits: Set<Long>?,
        martPages: Set<Long>?,
        conceptFloor: Double,
    ): ConceptSignal {
        if (conceptIds.isEmpty()) return ConceptSignal.NONE
        val universe = martUnits?.let { it.size + martPages.orEmpty().size }
        val conceptGraph = HashMap<GraphNodeRef, Double>()
        val conceptReach = HashMap<GraphNodeRef, Int>()
        val corroboration = HashMap<GraphNodeRef, Double>()
        conceptIds.distinct().forEach { qname ->
            val reach =
                graph.reach(
                    listOf(GraphNodeRef.concept(qname)),
                    edges,
                    graphHops,
                    martUnits,
                    martPages,
                )
            val specificity =
                specificity(
                    reach.count { (n, d) ->
                        d == 1 && n.kind != GraphNodeRef.CONCEPT
                    },
                    universe,
                )
            if (specificity >= conceptFloor) {
                reach.forEach { (n, d) ->
                    conceptReach.merge(n, d, ::minOf)
                    conceptGraph.merge(n, specificity / d, ::maxOf)
                }
            } else {
                reach.forEach { (n, d) -> corroboration.merge(n, specificity / d, ::maxOf) }
            }
        }
        return ConceptSignal(
            nodes =
                conceptReach
                    .filterKeys { it.kind in candidateKinds }
                    .map { (n, d) -> SignalNode(n.kind, n.id, conceptGraph.getValue(n), d) }
                    .sortedWith(compareBy({ it.distance }, { -it.score }, { it.kind }, { it.id })),
            corroboration =
                corroboration
                    .filterKeys { it.kind in candidateKinds }
                    .map { (n, score) -> SignalCorroboration(n.kind, n.id, score) }
                    .sortedWith(compareBy({ -it.score }, { it.kind }, { it.id })),
        )
    }

    private fun specificity(
        direct: Int,
        universe: Int?,
    ): Double {
        if (universe == null || universe <= 1 || direct <= 1) return 1.0
        return StrictMath.log(1.0 + universe.toDouble() / direct) / StrictMath.log(1.0 + universe)
    }
}
