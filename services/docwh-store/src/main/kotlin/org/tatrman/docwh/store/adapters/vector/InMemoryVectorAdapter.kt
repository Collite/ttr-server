// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.vector

import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.corpus.RunState
import org.tatrman.docwh.store.tx.SnapshotStore
import kotlin.math.sqrt

/**
 * In-memory vector plane — the wired adapter for the memory profile and the spec
 * double. Cosine KNN approximates pgvector's `vector_cosine_ops`; the real
 * `PgVectorAdapter` runs the ANN index. Keyed by
 * `(nodeKind, nodeId, modelId, modelVersion, runId)` (V9) — a run's re-embed overwrites its own vector
 * (idempotent), another run's or a new model version's coexists; KNN answers one hit per node.
 *
 * Visibility reads [annotations] the way the postgres adapter joins `runs_visibility`: the vector's run ACTIVE, and
 * for a chunk its `Chunk` annotation unsuperseded, of an ACTIVE run, and of an asked producer. Without [annotations]
 * (a bare spec double) every vector is visible.
 */
class InMemoryVectorAdapter(
    private val annotations: AnnotationPort? = null,
) : VectorPort,
    SnapshotStore {
    private data class Key(
        val nodeKind: String,
        val nodeId: Long,
        val modelId: String,
        val modelVersion: String,
        val runId: String,
    )

    private val store = linkedMapOf<Key, NodeVectorRecord>()

    override fun upsert(vectors: List<NodeVectorRecord>) {
        vectors.forEach { store[Key(it.nodeKind, it.nodeId, it.modelId, it.modelVersion, it.runId)] = it }
    }

    override fun deleteNodes(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Int {
        val gone = nodeIds.toSet()
        val keys = store.keys.filter { it.nodeKind == nodeKind && it.nodeId in gone }
        keys.forEach { store.remove(it) }
        return keys.size
    }

    /** Joins the snapshot transactor: a withdrawal that throws must leave its deleted vectors in place. */
    override fun snapshot(): () -> Unit {
        val copy = LinkedHashMap(store)
        return {
            store.clear()
            store.putAll(copy)
        }
    }

    override fun knn(
        query: FloatArray,
        modelId: String,
        modelVersion: String,
        k: Int,
        nodeKinds: Set<String>,
        allowedSourceIds: Set<Long>?,
        allowedPageIds: Set<Long>?,
        producers: Set<String>?,
    ): List<VectorHit> =
        store.values
            .asSequence()
            .filter { it.nodeKind in nodeKinds && it.modelId == modelId && it.modelVersion == modelVersion }
            .filter { inScope(it, allowedSourceIds, allowedPageIds) && visible(it, producers) }
            .map { VectorHit(it.nodeKind, it.nodeId, cosine(query, it.vector), it.unitId, it.sourceId, it.pageId) }
            .sortedWith(compareByDescending<VectorHit> { it.score }.thenBy { it.nodeKind }.thenBy { it.nodeId })
            .distinctBy { it.nodeKind to it.nodeId }
            .take(k.coerceAtLeast(1))
            .toList()

    override fun embedded(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Set<Long> {
        val ids = nodeIds.toSet()
        return store.values
            .filter { it.nodeKind == nodeKind && it.nodeId in ids && activeRun(it.runId) }
            .map { it.nodeId }
            .toSet()
    }

    override fun vectorsOf(
        nodeKind: String,
        nodeIds: Collection<Long>,
        modelId: String,
        modelVersion: String,
        runId: String?,
    ): Map<Long, FloatArray> {
        val ids = nodeIds.toSet()
        return store.values
            .filter { it.nodeKind == nodeKind && it.nodeId in ids && it.modelId == modelId }
            .filter {
                it.modelVersion == modelVersion &&
                    (
                        if (runId ==
                            null
                        ) {
                            activeRun(it.runId)
                        } else {
                            it.runId == runId
                        }
                    )
            }.associate { it.nodeId to it.vector }
    }

    /** Whether [runId] is ACTIVE (with no [annotations] — a bare spec double — every run is). */
    private fun activeRun(runId: String): Boolean = annotations?.runState(runId)?.let { it == RunState.ACTIVE } ?: true

    private fun inScope(
        v: NodeVectorRecord,
        allowedSourceIds: Set<Long>?,
        allowedPageIds: Set<Long>?,
    ): Boolean =
        when (v.nodeKind) {
            NodeVectorRecord.CHUNK -> allowedSourceIds == null || v.sourceId in allowedSourceIds
            NodeVectorRecord.PAGE -> allowedPageIds == null || v.pageId in allowedPageIds
            else -> false
        }

    private fun visible(
        v: NodeVectorRecord,
        producers: Set<String>?,
    ): Boolean {
        val port = annotations ?: return true
        if (port.runState(v.runId) != RunState.ACTIVE) return false
        if (v.nodeKind != NodeVectorRecord.CHUNK) return true
        val chunk = port.get(v.nodeId) ?: return false
        return chunk.supersededBy == null &&
            port.runState(chunk.runId) == RunState.ACTIVE &&
            (producers == null || chunk.producer in producers)
    }

    private fun cosine(
        a: FloatArray,
        b: FloatArray,
    ): Double {
        if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i].toDouble()
            na += a[i].toDouble() * a[i].toDouble()
            nb += b[i].toDouble() * b[i].toDouble()
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom == 0.0) 0.0 else dot / denom
    }
}
