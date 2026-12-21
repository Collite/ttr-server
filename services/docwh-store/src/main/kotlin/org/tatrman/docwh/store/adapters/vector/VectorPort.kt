// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.vector

/**
 * The vector plane (`NodeVector`, table `doc_vectors`) of the conformed single-model
 * corpus. Since V5 a vector belongs to a NODE — a `Chunk` annotation
 * (`node_kind = chunk`) or a page (`node_kind = page`) — and to the run that embedded it: keyed by
 * `(nodeKind, nodeId, modelId, modelVersion, runId)` (V9), so a model upgrade is still a
 * clean dual-write re-embed and a candidate embed run's vector sits beside the live one instead of
 * replacing it: visibility applies to vectors exactly as to annotations.
 *
 * The vector write is the ONLY non-atomic edge of ingestion (the embedding call
 * is out-of-band — docwh-pipeline's `embed` family, `POST /load/vectors`),
 * so the plane lives outside the one-tx fan-out.
 */
interface VectorPort {
    /** Idempotent upsert keyed by `(nodeKind, nodeId, modelId, modelVersion, runId)`. */
    fun upsert(vectors: List<NodeVectorRecord>)

    /** A withdrawal: delete the vectors of [nodeIds] of [nodeKind], of every model and run; answers how many. */
    fun deleteNodes(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Int

    /**
     * KNN recall (cosine) among the vectors of the model that embedded [query] ([modelId] + [modelVersion]), of the
     * [nodeKinds] asked (`chunk`, `page`), whose run is ACTIVE:
     *  - a chunk also needs its `Chunk` annotation unsuperseded and that annotation's run ACTIVE, a producer in
     *    [producers] (null = any family), and its unit's source in [allowedSourceIds];
     *  - a page needs to be in [allowedPageIds].
     * Null scopes are the service identity's or the admin `*` scope: no mart filter. One hit per node, best first.
     */
    fun knn(
        query: FloatArray,
        modelId: String,
        modelVersion: String,
        k: Int,
        nodeKinds: Set<String>,
        allowedSourceIds: Set<Long>?,
        allowedPageIds: Set<Long>?,
        producers: Set<String>? = null,
    ): List<VectorHit>

    /**
     * Which of [nodeIds] of [nodeKind] have a vector of an ACTIVE run under any model (the page backfill's worklist;
     * a candidate's vector does not count).
     */
    fun embedded(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Set<Long>

    /**
     * The vectors of [nodeIds] of [nodeKind] in one model (MMR's similarity): an ACTIVE run's, or [runId]'s when the
     * caller names a run (a candidate's); a node without one is absent.
     */
    fun vectorsOf(
        nodeKind: String,
        nodeIds: Collection<Long>,
        modelId: String,
        modelVersion: String,
        runId: String? = null,
    ): Map<Long, FloatArray>
}

/**
 * One vector to store. A chunk's [unitId]/[sourceId] and a page's [pageId] are what the memory profile filters by (the
 * postgres adapter joins them); [runId] is the embedding run's.
 */
data class NodeVectorRecord(
    val nodeKind: String,
    val nodeId: Long,
    val vector: FloatArray,
    val modelId: String,
    val modelVersion: String,
    val runId: String,
    val unitId: Long? = null,
    val sourceId: Long? = null,
    val pageId: Long? = null,
) {
    companion object {
        const val CHUNK = "chunk"
        const val PAGE = "page"
        val KINDS = setOf(CHUNK, PAGE)
    }
}

/**
 * A recall hit: [nodeId] is the `Chunk` annotation ([unitId] the section it spans, [sourceId] its source) or the page
 * ([pageId]) whose vector matched.
 */
data class VectorHit(
    val nodeKind: String,
    val nodeId: Long,
    val score: Double,
    val unitId: Long? = null,
    val sourceId: Long? = null,
    val pageId: Long? = null,
)
