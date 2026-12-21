// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.exposed

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.tatrman.docwh.store.adapters.graph.EDGE_KEY_PROPERTY
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphExport
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort

/**
 * The adjacency arm of the graph plane on Postgres — `graph_nodes` / `graph_edges` (V4, V6). The rollback arm of
 * `docwh.store.storage.graph = age | adjacency`, so it keeps the whole port contract:
 * a concept node is keyed by its qname, an edge by `(from, to, kind, edge_key)` with `edge_key` the
 * `annotation_id` property ('' when keyless), and a re-relate replaces the edge's weight and `properties` JSONB.
 * Runs inside the caller's `Transactor`. [walk] is a recursive CTE over both edge directions.
 *
 * Properties round-trip through JSONB: a string stays a string, a boolean a boolean, and a number comes back a
 * `Long` when it has no fraction or exponent, else a `Double`. So a `Double` with an integral value large enough
 * for `jsonb` to print without a point (1e20) would read back as a `Long` — no property written here is one.
 */
class ExposedGraphAdapter :
    GraphPort,
    GraphExport {
    override fun upsertNode(node: GraphNodeRef) = upsertNodes(listOf(node))

    override fun relate(
        from: GraphNodeRef,
        to: GraphNodeRef,
        kind: GraphEdgeKind,
        weight: Double,
        properties: Map<String, Any>,
    ) = relateAll(listOf(GraphEdgeRef(from, to, kind, weight, properties)))

    override fun relateAll(edges: List<GraphEdgeRef>) {
        if (edges.isEmpty()) return
        upsertNodes(edges.flatMap { listOf(it.from, it.to) })
        // the later of two edges with one identity wins, as two relate() calls: Postgres refuses an
        // ON CONFLICT DO UPDATE that would touch one row twice in a statement
        val last = edges.associateBy { Identity.of(it) }.values.toList()
        GraphEdges.batchUpsert(last, shouldReturnGeneratedValues = false) { e ->
            this[GraphEdges.fromKind] = kindOf(e.from)
            this[GraphEdges.fromId] = e.from.id
            this[GraphEdges.fromQname] = qnameOf(e.from)
            this[GraphEdges.toKind] = kindOf(e.to)
            this[GraphEdges.toId] = e.to.id
            this[GraphEdges.toQname] = qnameOf(e.to)
            this[GraphEdges.kind] = e.kind.name
            this[GraphEdges.weight] = e.weight
            this[GraphEdges.edgeKey] = edgeKeyOf(e)
            this[GraphEdges.properties] = encode(e.properties)
        }
    }

    /**
     * One `DELETE … WHERE (<key columns>) IN (VALUES …)` per [UNRELATE_BATCH] identities, every value bound: a promote
     * that retires a run of 20k mentions is 20 statements inside its transaction, not 20k.
     */
    override fun unrelateAll(edges: List<GraphEdgeRef>) {
        val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
        edges.map { Identity.of(it) }.distinct().chunked(UNRELATE_BATCH).forEach { batch ->
            jdbc
                .prepareStatement(
                    "DELETE FROM graph_edges WHERE (from_kind, from_id, from_qname, to_kind, to_id, to_qname, kind, " +
                        "edge_key) IN (VALUES ${batch.joinToString(",") { IDENTITY_ROW }})",
                ).use { ps ->
                    var i = 1
                    batch.forEach { id ->
                        ps.setString(i++, id.fromKind)
                        ps.setLong(i++, id.fromId)
                        ps.setString(i++, id.fromQname)
                        ps.setString(i++, id.toKind)
                        ps.setLong(i++, id.toId)
                        ps.setString(i++, id.toQname)
                        ps.setString(i++, id.kind)
                        ps.setString(i++, id.edgeKey)
                    }
                    ps.executeUpdate()
                }
        }
    }

    /** Per stored kind: the edges out of the nodes, the edges into them, then the nodes; a concept is refused. */
    override fun removeNodes(nodes: Collection<GraphNodeRef>) {
        nodes.groupBy { kindOf(it) }.forEach { (kind, group) ->
            require(kind != GraphNodeRef.CONCEPT) { "a withdrawal never removes a concept node (they are shared)" }
            val ids = group.map { it.id }
            updateByIds(
                "DELETE FROM graph_edges WHERE from_kind = ? AND from_qname = '' AND from_id = ANY(?)",
                ids,
                kind,
            )
            updateByIds("DELETE FROM graph_edges WHERE to_kind = ? AND to_qname = '' AND to_id = ANY(?)", ids, kind)
            updateByIds("DELETE FROM graph_nodes WHERE kind = ? AND qname = '' AND id = ANY(?)", ids, kind)
        }
    }

    override fun neighbors(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> =
        edgesWhere(
            (GraphEdges.fromKind eq kindOf(node)) and (GraphEdges.fromId eq node.id) and
                (GraphEdges.fromQname eq qnameOf(node)),
            edges,
        )

    override fun incoming(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> =
        edgesWhere(
            (GraphEdges.toKind eq kindOf(node)) and (GraphEdges.toId eq node.id) and
                (GraphEdges.toQname eq qnameOf(node)),
            edges,
        )

    /** The adjacency arm keeps no concept attributes (labels, status) on the node: the `concepts` table holds them. */
    override fun upsertConcept(concept: GraphConcept) = upsertNode(GraphNodeRef.concept(concept.qname))

    override fun allNodes(): List<GraphNodeRef> =
        GraphNodes.selectAll().map { nodeOf(it[GraphNodes.kind], it[GraphNodes.id], it[GraphNodes.qname]) }

    override fun allEdges(): List<GraphEdgeRef> = GraphEdges.selectAll().map { it.toEdge() }

    override fun conceptEdges(kinds: Set<GraphEdgeKind>): List<GraphEdgeRef> =
        if (kinds.isEmpty()) {
            emptyList()
        } else {
            edgesWhere(
                (GraphEdges.fromKind eq GraphNodeRef.CONCEPT) and (GraphEdges.toKind eq GraphNodeRef.CONCEPT),
                kinds,
            )
        }

    /** A recursive CTE: a node's distance is the least depth it is reached at. */
    override fun reach(
        seeds: List<GraphNodeRef>,
        edges: Set<GraphEdgeKind>,
        hops: Int,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): Map<GraphNodeRef, Int> {
        if (seeds.isEmpty() || hops <= 0) return emptyMap()
        val kinds = (if (edges.isEmpty()) GraphEdgeKind.entries.toSet() else edges).map { it.name }
        // Kinds are enum names, hops an Int; node kinds, qnames and the mart ids are bound as parameters.
        val kindList = kinds.joinToString(",") { "'$it'" }
        val unitClause = if (martUnitIds == null) "" else "AND (n.kind <> '${GraphNodeRef.UNIT}' OR n.id = ANY(?))"
        val pageClause = if (martPageIds == null) "" else "AND (n.kind <> '${GraphNodeRef.PAGE}' OR n.id = ANY(?))"
        val seedValues = seeds.joinToString(",") { "(?::text, ?::bigint, ?::text)" }
        val sql =
            """
            WITH RECURSIVE w(kind, id, qname, depth) AS (
              SELECT k, i, q, 0 FROM (VALUES $seedValues) AS s(k, i, q)
              UNION
              SELECT n.kind, n.id, n.qname, w.depth + 1
              FROM w CROSS JOIN LATERAL (
                SELECT e.to_kind, e.to_id, e.to_qname FROM graph_edges e
                 WHERE e.from_kind = w.kind AND e.from_id = w.id AND e.from_qname = w.qname AND e.kind IN ($kindList)
                UNION ALL
                SELECT e.from_kind, e.from_id, e.from_qname FROM graph_edges e
                 WHERE e.to_kind = w.kind AND e.to_id = w.id AND e.to_qname = w.qname AND e.kind IN ($kindList)
              ) AS n(kind, id, qname)
              WHERE w.depth < $hops $unitClause $pageClause
            )
            SELECT kind, id, qname, min(depth) FROM w WHERE depth > 0 GROUP BY kind, id, qname
            """.trimIndent()
        val jdbc = TransactionManager.current().connection.connection as java.sql.Connection
        val seedSet = seeds.map { it.normalized() }.toSet()
        return jdbc.prepareStatement(sql).use { ps ->
            var i = 1
            seeds.forEach {
                ps.setString(i++, kindOf(it))
                ps.setLong(i++, it.id)
                ps.setString(i++, qnameOf(it))
            }
            if (martUnitIds != null) ps.setArray(i++, jdbc.createArrayOf("bigint", martUnitIds.toTypedArray()))
            if (martPageIds != null) ps.setArray(i, jdbc.createArrayOf("bigint", martPageIds.toTypedArray()))
            ps.executeQuery().use { rs ->
                val out = linkedMapOf<GraphNodeRef, Int>()
                while (rs.next()) {
                    val node = nodeOf(rs.getString(1), rs.getLong(2), rs.getString(3))
                    if (node !in seedSet) out[node] = rs.getInt(4)
                }
                out
            }
        }
    }

    private fun upsertNodes(nodes: List<GraphNodeRef>) {
        GraphNodes.batchInsert(nodes.distinct(), ignore = true, shouldReturnGeneratedValues = false) { n ->
            this[GraphNodes.kind] = kindOf(n)
            this[GraphNodes.id] = n.id
            this[GraphNodes.qname] = qnameOf(n)
        }
    }

    private fun edgesWhere(
        base: Op<Boolean>,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> =
        GraphEdges
            .selectAll()
            .where { if (edges.isEmpty()) base else base and (GraphEdges.kind inList edges.map { it.name }) }
            .map { it.toEdge() }

    private fun org.jetbrains.exposed.v1.core.ResultRow.toEdge() =
        GraphEdgeRef(
            from = nodeOf(this[GraphEdges.fromKind], this[GraphEdges.fromId], this[GraphEdges.fromQname]),
            to = nodeOf(this[GraphEdges.toKind], this[GraphEdges.toId], this[GraphEdges.toQname]),
            kind = GraphEdgeKind.valueOf(this[GraphEdges.kind]),
            weight = this[GraphEdges.weight],
            properties = decode(this[GraphEdges.properties]),
        )

    /** An edge's key columns, as the primary key compares them. */
    private data class Identity(
        val fromKind: String,
        val fromId: Long,
        val fromQname: String,
        val toKind: String,
        val toId: Long,
        val toQname: String,
        val kind: String,
        val edgeKey: String,
    ) {
        companion object {
            fun of(e: GraphEdgeRef) =
                Identity(
                    kindOf(e.from),
                    e.from.id,
                    qnameOf(e.from),
                    kindOf(e.to),
                    e.to.id,
                    qnameOf(e.to),
                    e.kind.name,
                    edgeKeyOf(e),
                )
        }
    }

    private companion object {
        /** Identities per `DELETE` of [unrelateAll]: 8 bound values each, far under the protocol's 32 767. */
        const val UNRELATE_BATCH = 1_000

        /** One identity of [unrelateAll]'s `VALUES` list, in the primary key's column order. */
        const val IDENTITY_ROW = "(?::text, ?::bigint, ?::text, ?::text, ?::bigint, ?::text, ?::text, ?::text)"

        /** The stored kind: `unit` for a pre-DX `part` (V5 renamed the stored rows). */
        fun kindOf(node: GraphNodeRef): String = node.normalized().kind

        /** A concept's qname, '' for every other node (the key column is NOT NULL). */
        fun qnameOf(node: GraphNodeRef): String =
            if (node.kind == GraphNodeRef.CONCEPT) requireNotNull(node.qname) { "concept node without qname" } else ""

        fun edgeKeyOf(e: GraphEdgeRef): String = e.properties[EDGE_KEY_PROPERTY]?.toString() ?: ""

        fun nodeOf(
            kind: String,
            id: Long,
            qname: String,
        ): GraphNodeRef = if (kind == GraphNodeRef.CONCEPT) GraphNodeRef.concept(qname) else GraphNodeRef(kind, id)

        fun encode(properties: Map<String, Any>): String =
            JsonObject(
                properties.mapValues { (k, v) ->
                    when (v) {
                        is String -> JsonPrimitive(v)
                        is Number -> JsonPrimitive(v)
                        is Boolean -> JsonPrimitive(v)
                        else -> throw IllegalArgumentException(
                            "edge property '$k': ${v::class.simpleName} is not storable",
                        )
                    }
                },
            ).toString()

        fun decode(json: String): Map<String, Any> =
            Json.parseToJsonElement(json).jsonObject.mapValues { (_, v) ->
                val p = v.jsonPrimitive
                when {
                    p.isString -> p.content
                    p.booleanOrNull != null -> p.booleanOrNull!!
                    p.content.any { it == '.' || it == 'e' || it == 'E' } -> p.content.toDouble()
                    else -> p.content.toLong()
                }
            }
    }
}
