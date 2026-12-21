// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.vector.NodeVectorRecord
import org.tatrman.docwh.store.adapters.vector.VectorHit
import org.tatrman.docwh.store.adapters.vector.VectorPort

/**
 * The live vector plane on pgvector. Upsert is keyed by
 * `(node_kind, node_id, model_id, model_version, run_id)` (V9: a candidate embed run's vector sits beside
 * the live one; a run's re-embed is idempotent); KNN uses the cosine operator `<=>` over the ivfflat index, one query
 * per node kind asked, and answers one hit per node — two ACTIVE runs can each hold a vector of one node (the legacy
 * embed under the chunk's run, the `embed` family under its own), so the index query fetches [OVERFETCH] × k and the
 * best of each node is kept:
 *  - chunks join chunk → annotation → unit for the source-id mart filter, and `runs_visibility` twice — the vector's
 *    run and the chunk's run must both be ACTIVE, the chunk unsuperseded, its producer one of the asked
 *    chunking families;
 *  - pages join `pages` and the vector's run, filtered to the mart's page ids.
 * Both filter to the model that embedded the query. Integration-verified (the unit gate uses the in-memory adapter).
 *
 * The embedding vector is inlined as a `'[…]'::vector` literal — the floats are
 * server-produced (never user input), which sidesteps Exposed param binding for
 * the pgvector type; the ids are server-side Longs. The model key and the producers (a getContext call may name its
 * chunking family) are bound.
 */
class PgVectorAdapter : VectorPort {
    /** `doc_vectors` lost its FK in V5, so nothing cascades here. */
    override fun deleteNodes(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Int = updateByIds("DELETE FROM doc_vectors WHERE node_kind = ? AND node_id = ANY(?)", nodeIds, nodeKind)

    override fun upsert(vectors: List<NodeVectorRecord>) {
        if (vectors.isEmpty()) return
        val tx = TransactionManager.current()
        // One multi-row upsert per call rather than a round-trip per vector — a
        // source's chunks land in a single statement. Floats are server-produced;
        // the node kind is one of two constants, the model key and run id are bound.
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val values =
            vectors.joinToString(",") { v ->
                require(v.nodeKind in NodeVectorRecord.KINDS) { "node kind ${v.nodeKind}" }
                args += TextColumnType() to v.modelId
                args += TextColumnType() to v.modelVersion
                args += TextColumnType() to v.runId
                "('${v.nodeKind}', ${v.nodeId}, ?, ?, '${literal(v.vector)}'::vector, ?)"
            }
        tx.exec(
            "INSERT INTO doc_vectors(node_kind, node_id, model_id, model_version, embedding, run_id) " +
                "VALUES $values " +
                "ON CONFLICT (node_kind, node_id, model_id, model_version, run_id) " +
                "DO UPDATE SET embedding = EXCLUDED.embedding",
            args = args,
        )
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
    ): List<VectorHit> {
        val limit = k.coerceAtLeast(1)
        val fetch = limit * OVERFETCH
        val q = "'${literal(query)}'::vector"
        val hits = mutableListOf<VectorHit>()
        if (NodeVectorRecord.CHUNK in nodeKinds &&
            allowedSourceIds?.isEmpty() != true &&
            producers?.isEmpty() != true
        ) {
            val sourceFilter = allowedSourceIds?.let { "AND u.source_id IN (${it.joinToString(",")})" }.orEmpty()
            val producerFilter = producers?.let { p -> "AND a.producer IN (${p.joinToString(",") { "?" }})" }.orEmpty()
            hits +=
                select(
                    "SELECT dv.node_id AS node_id, a.unit_id AS unit_id, u.source_id AS source_id, " +
                        "1 - (dv.embedding <=> $q) AS score " +
                        "FROM doc_vectors dv JOIN annotations a ON a.id = dv.node_id AND a.type = 'Chunk' " +
                        "JOIN units u ON u.id = a.unit_id " +
                        "JOIN runs_visibility rv ON rv.run_id = dv.run_id AND rv.visibility = 'ACTIVE' " +
                        "JOIN runs_visibility ra ON ra.run_id = a.run_id AND ra.visibility = 'ACTIVE' " +
                        "WHERE dv.node_kind = 'chunk' AND a.superseded_by IS NULL " +
                        "AND dv.model_id = ? AND dv.model_version = ? $sourceFilter $producerFilter " +
                        "ORDER BY dv.embedding <=> $q LIMIT $fetch",
                    listOf(modelId, modelVersion) + producers.orEmpty(),
                ) { rs ->
                    VectorHit(
                        NodeVectorRecord.CHUNK,
                        rs.getLong("node_id"),
                        rs.getDouble("score"),
                        unitId = rs.getLong("unit_id"),
                        sourceId = rs.getLong("source_id"),
                    )
                }
        }
        if (NodeVectorRecord.PAGE in nodeKinds && allowedPageIds?.isEmpty() != true) {
            val pageFilter = allowedPageIds?.let { "AND p.id IN (${it.joinToString(",")})" }.orEmpty()
            hits +=
                select(
                    "SELECT dv.node_id AS node_id, 1 - (dv.embedding <=> $q) AS score " +
                        "FROM doc_vectors dv JOIN pages p ON p.id = dv.node_id " +
                        "JOIN runs_visibility rv ON rv.run_id = dv.run_id AND rv.visibility = 'ACTIVE' " +
                        "WHERE dv.node_kind = 'page' AND dv.model_id = ? AND dv.model_version = ? $pageFilter " +
                        "ORDER BY dv.embedding <=> $q LIMIT $fetch",
                    listOf(modelId, modelVersion),
                ) { rs ->
                    val id = rs.getLong("node_id")
                    VectorHit(NodeVectorRecord.PAGE, id, rs.getDouble("score"), pageId = id)
                }
        }
        return hits
            .sortedWith(compareByDescending<VectorHit> { it.score }.thenBy { it.nodeKind }.thenBy { it.nodeId })
            .distinctBy { it.nodeKind to it.nodeId }
            .take(limit)
    }

    override fun embedded(
        nodeKind: String,
        nodeIds: Collection<Long>,
    ): Set<Long> {
        if (nodeIds.isEmpty()) return emptySet()
        require(nodeKind in NodeVectorRecord.KINDS) { "node kind $nodeKind" }
        // an ACTIVE run's vector only — a candidate's must not stop the backfill from embedding a live node
        return select(
            "SELECT DISTINCT dv.node_id AS node_id FROM doc_vectors dv " +
                "JOIN runs_visibility rv ON rv.run_id = dv.run_id AND rv.visibility = 'ACTIVE' " +
                "WHERE dv.node_kind = '$nodeKind' AND dv.node_id IN (${nodeIds.joinToString(",")})",
            emptyList(),
        ) { rs -> rs.getLong("node_id") }.toSet()
    }

    override fun vectorsOf(
        nodeKind: String,
        nodeIds: Collection<Long>,
        modelId: String,
        modelVersion: String,
        runId: String?,
    ): Map<Long, FloatArray> {
        if (nodeIds.isEmpty()) return emptyMap()
        require(nodeKind in NodeVectorRecord.KINDS) { "node kind $nodeKind" }
        val run =
            if (runId == null) {
                "JOIN runs_visibility rv ON rv.run_id = dv.run_id AND rv.visibility = 'ACTIVE' "
            } else {
                ""
            }
        return select(
            "SELECT dv.node_id AS node_id, dv.embedding::text AS embedding FROM doc_vectors dv $run" +
                "WHERE dv.node_kind = '$nodeKind' AND dv.node_id IN (${nodeIds.joinToString(",")}) " +
                "AND dv.model_id = ? AND dv.model_version = ?" + if (runId == null) "" else " AND dv.run_id = ?",
            listOfNotNull(modelId, modelVersion, runId),
        ) { rs -> rs.getLong("node_id") to parse(rs.getString("embedding")) }.toMap()
    }

    private fun <T> select(
        sql: String,
        bound: List<String>,
        row: (java.sql.ResultSet) -> T,
    ): List<T> =
        TransactionManager.current().exec(sql, args = bound.map { TextColumnType() to it }) { rs ->
            val out = mutableListOf<T>()
            while (rs.next()) out += row(rs)
            out.toList()
        } ?: emptyList()

    private fun literal(v: FloatArray): String = v.joinToString(",", "[", "]")

    private companion object {
        /** The index query's head room per hit: a node can hold one vector per ACTIVE run (see the class KDoc). */
        const val OVERFETCH = 3
    }

    /** pgvector's text form `[1,2.5,…]`. */
    private fun parse(text: String): FloatArray =
        text
            .trim('[', ']')
            .split(',')
            .filter { it.isNotBlank() }
            .map { it.trim().toFloat() }
            .toFloatArray()
}
