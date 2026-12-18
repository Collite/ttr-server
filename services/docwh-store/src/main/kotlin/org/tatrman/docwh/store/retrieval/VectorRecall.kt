// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import org.tatrman.docwh.store.adapters.vector.VectorHit
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docwh.store.tx.Transactor

/** The hits and the model that embedded the query (null when nothing was embedded). */
data class VectorRecallResult(
    val hits: List<VectorHit>,
    val modelId: String?,
    val modelVersion: String?,
) {
    companion object {
        val NONE = VectorRecallResult(emptyList(), null, null)
    }
}

/**
 * The vector recall plane: embeds the query in the conformed space, then KNN over the
 * mart's chunks (of the asked chunking families) and pages, among the vectors of the model that embedded the query
 * and of ACTIVE runs ([VectorPort.knn]). Query-time embedding stays here; the corpus side's one sink is
 * `POST /load/vectors`.
 */
class VectorRecall(
    private val vector: VectorPort,
    private val embeddings: EmbeddingsPort,
    private val transactor: Transactor,
) {
    suspend fun recall(
        queryText: String,
        k: Int,
        nodeKinds: Set<String>,
        allowedSourceIds: Set<Long>?,
        allowedPageIds: Set<Long>?,
        producers: Set<String>?,
    ): VectorRecallResult {
        if (queryText.isBlank() || nodeKinds.isEmpty()) return VectorRecallResult.NONE
        val embedded = embeddings.embed(listOf(queryText))
        val query = embedded.vectors.firstOrNull() ?: return VectorRecallResult.NONE
        // the embed round-trip above runs outside any transaction; only the KNN reads the store
        val hits =
            transactor.read {
                vector.knn(
                    query,
                    embedded.modelId,
                    embedded.modelVersion,
                    k,
                    nodeKinds,
                    allowedSourceIds,
                    allowedPageIds,
                    producers,
                )
            }
        return VectorRecallResult(hits, embedded.modelId, embedded.modelVersion)
    }
}
