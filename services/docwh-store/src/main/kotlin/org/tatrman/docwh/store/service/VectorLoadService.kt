// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.annotation.AnnotationPort
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.adapters.vector.VectorPort
import org.tatrman.docwh.store.tx.Transactor

/** One `NodeVector` of a `POST /load/vectors` body. */
data class NodeVectorInput(
    val nodeKind: String,
    val nodeId: Long,
    val vector: FloatArray,
    val modelId: String,
    val modelVersion: String,
    val runId: String,
)

/**
 * `POST /load/vectors`: THE write path of the pipeline's `embed` family — the one sink of the vector plane
 *. Each vector is checked before anything is written, in one transaction:
 *  - its length is the corpus dimension (`docwh.store.embed.dimensions`) — 422 `vectors/dimension`;
 *  - its node exists: a `chunk` is an annotation of type `Chunk`, a `page` a page — 422 `vectors/node`;
 *  - the model is named — 422 `vectors/model`;
 *  - its run is one the store knows (`runs_visibility`, a load recorded it) — 422 `run/not-found`;
 *  - no other vector of the body has its key `(node_kind, node_id, model_id, model_version, run_id)` — 422
 *    `vectors/duplicate` (Postgres' one `INSERT … ON CONFLICT` cannot update a row twice).
 * Then every vector is upserted by that key (V9: the run is part of it). A vector's run is its embed
 * run: retrieval reads it while that run is ACTIVE (and, for a chunk, while the chunk's own run is), so a re-embed is a
 * candidate generation until promoted, exactly as annotations — beside the live vector, never over it.
 */
class VectorLoadService(
    private val relational: RelationalPort,
    private val annotations: AnnotationPort,
    private val vector: VectorPort,
    private val transactor: Transactor,
    private val dimensions: Int,
) {
    fun load(vectors: List<NodeVectorInput>): Int {
        if (vectors.isEmpty()) return 0
        vectors
            .groupingBy { listOf(it.nodeKind, it.nodeId, it.modelId, it.modelVersion, it.runId) }
            .eachCount()
            .entries
            .firstOrNull { it.value > 1 }
            ?.let { (key, n) ->
                val (kind, id, model, version, run) = key
                throw LoadRefusedException(
                    422,
                    "vectors/duplicate",
                    "$kind $id under $model@$version in $run: $n vectors",
                )
            }
        return transactor.inTransaction {
            val records =
                vectors.map { v ->
                    if (v.vector.size != dimensions) {
                        throw LoadRefusedException(
                            422,
                            "vectors/dimension",
                            "${v.nodeKind} ${v.nodeId}: ${v.vector.size} dimensions, the corpus has $dimensions",
                        )
                    }
                    if (v.modelId.isBlank() || v.modelVersion.isBlank()) {
                        throw LoadRefusedException(
                            422,
                            "vectors/model",
                            "${v.nodeKind} ${v.nodeId}: model_id and model_version required",
                        )
                    }
                    if (annotations.runState(v.runId) == null) throw LoadRefusedException(422, "run/not-found", v.runId)
                    when (v.nodeKind) {
                        NodeVectorRecord.CHUNK -> {
                            val chunk =
                                annotations.get(v.nodeId)?.takeIf { it.type == CHUNK }
                                    ?: throw LoadRefusedException(
                                        422,
                                        "vectors/node",
                                        "chunk ${v.nodeId}: no Chunk annotation",
                                    )
                            val unit = relational.getUnit(chunk.unitId)
                            NodeVectorRecord(
                                NodeVectorRecord.CHUNK,
                                v.nodeId,
                                v.vector,
                                v.modelId,
                                v.modelVersion,
                                v.runId,
                                unitId = chunk.unitId,
                                sourceId = unit?.sourceId,
                            )
                        }
                        NodeVectorRecord.PAGE -> {
                            relational.getPage(v.nodeId)
                                ?: throw LoadRefusedException(422, "vectors/node", "page ${v.nodeId}: no such page")
                            NodeVectorRecord(
                                NodeVectorRecord.PAGE,
                                v.nodeId,
                                v.vector,
                                v.modelId,
                                v.modelVersion,
                                v.runId,
                                pageId = v.nodeId,
                            )
                        }
                        else ->
                            throw LoadRefusedException(422, "vectors/node", "node_kind '${v.nodeKind}': chunk | page")
                    }
                }
            vector.upsert(records)
            records.size
        }
    }

    private companion object {
        const val CHUNK = "Chunk"
    }
}
