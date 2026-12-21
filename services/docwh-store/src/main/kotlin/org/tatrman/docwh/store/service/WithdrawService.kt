// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.fulltext.FullTextPort
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.corpus.NodeKind
import org.tatrman.docwh.store.tx.Transactor

/** What a withdrawal removed, and the pages it left because another document also feeds them. */
data class WithdrawResult(
    val documentId: String,
    val sourceIds: List<Long>,
    val units: Int,
    val annotations: Int,
    val chunkVectors: Int,
    val pageVectors: Int,
    val memberships: Int,
    val pagesDropped: List<Long>,
    val pagesKept: List<Long>,
)

/**
 * The Store's half of withdrawing a registered document: every source whose metadata `documentId` is
 * [WithdrawResult.documentId], of every version, leaves the warehouse, in ONE transaction:
 * - its units, their annotations (Chunks, Mentions, imports), the chunks' vectors, its graph nodes with every edge
 *   touching them (`CONTAINS`, `MENTIONS`, `DERIVED_FROM` into it), its mart memberships and its full text;
 * - the pages derived from it alone (every `DERIVED_FROM` target is one of its units or sources), with their vectors,
 *   memberships, graph nodes and `page_loads` rows.
 *
 * A page that another document also feeds stays, minus its edges into this one ([WithdrawResult.pagesKept]): its
 * subject is compiled again by the pipeline's reprocess. Concepts stay (shared). Nothing here keeps a record: the
 * pipeline keeps the withdrawal's, and a second call finds no source and removes nothing.
 *
 * Every id is read before the first delete, and children go before their parents where nothing cascades. A throw
 * anywhere rolls the whole withdrawal back ([Transactor]).
 */
class WithdrawService(
    private val relational: RelationalPort,
    private val annotations: AnnotationPort,
    private val vector: VectorPort,
    private val notebooks: NotebookPort,
    private val graph: GraphPort,
    private val fullText: FullTextPort,
    private val tx: Transactor,
) {
    fun withdraw(documentId: String): WithdrawResult {
        require(documentId.isNotBlank()) { "documentId is required" }
        return tx.inTransaction {
            val sourceIds =
                relational
                    .sourcesOfDocument(documentId, null)
                    .map { it.id }
                    .distinct()
                    .sorted()
            val unitIds = relational.unitIdsOfSources(sourceIds)
            val annotationIds = annotations.idsOfUnits(unitIds)
            val own =
                sourceIds.map { GraphNodeRef(GraphNodeRef.SOURCE, it) }.toSet() +
                    unitIds.map { GraphNodeRef(GraphNodeRef.UNIT, it) }
            val derived =
                own
                    .flatMap { graph.incoming(it, DERIVED) }
                    .map { it.from.normalized() }
                    .filter { it.kind == GraphNodeRef.PAGE }
                    .toSet()
            val (dropped, kept) =
                derived.partition { page -> graph.neighbors(page, DERIVED).all { it.to.normalized() in own } }
            val pagesDropped = dropped.map { it.id }.sorted()

            val chunkVectors = vector.deleteNodes(NodeVectorRecord.CHUNK, annotationIds)
            val pageVectors = vector.deleteNodes(NodeVectorRecord.PAGE, pagesDropped)
            val memberships =
                notebooks.removeMembers(NodeKind.SOURCE, sourceIds) +
                    notebooks.removeMembers(NodeKind.PAGE, pagesDropped)
            graph.removeNodes(own + dropped)
            fullText.remove(unitIds, pagesDropped)
            val annotationCount = annotations.deleteOfUnits(unitIds)
            relational.deletePages(pagesDropped)
            relational.deleteSources(sourceIds)

            WithdrawResult(
                documentId = documentId,
                sourceIds = sourceIds,
                units = unitIds.size,
                annotations = annotationCount,
                chunkVectors = chunkVectors,
                pageVectors = pageVectors,
                memberships = memberships,
                pagesDropped = pagesDropped,
                pagesKept = kept.map { it.id }.sorted(),
            )
        }
    }

    private companion object {
        val DERIVED = setOf(GraphEdgeKind.DERIVED_FROM)
    }
}
