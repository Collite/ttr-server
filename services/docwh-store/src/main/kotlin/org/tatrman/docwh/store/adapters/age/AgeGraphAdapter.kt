// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.age

import org.tatrman.docwh.store.adapters.graph.EDGE_KEY_PROPERTY
import org.tatrman.docwh.store.adapters.graph.EndpointSchema
import org.tatrman.docwh.store.adapters.graph.EndpointSchema.ENDPOINTS
import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphExport
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort

/**
 * The graph plane on Apache AGE: the graph
 * `docwh_graph` with node labels `Source · Unit · Page · Concept · Entity`,
 * keyed by the corpus id in property `id` (concepts by `qname`). Edge labels are
 * the [GraphEdgeKind] names. Runs inside the caller's `Transactor` via
 * [AgeSession] — one transaction with the relational planes.
 *
 * What AGE 1.8.0 (PG18) does and does not take, as reflected in the queries below:
 *  - no relationship-type alternation (`[:A|B*1..2]` is a syntax error) and any
 *    predicate over a variable-length edge list (`all(r IN relationships(p) …)`,
 *    `[r*1..2] … WHERE all(x IN r …)`) fails with "no relation entry for relid 2";
 *  - UNDIRECTED or untyped edge patterns are pathologically slow at the benchmark corpus size
 *    (an untyped hop-1 from a concept: 6.7 s; typed-undirected hop-2: 1.6–3.7 s;
 *    the same hop-2 typed AND directed with labelled endpoints: 3.5 ms) — so
 *    [walk] expands, at query-build time, every directed labelled path the
 *    endpoint schema allows from the seed's label ([EndpointSchema.paths]), and
 *    UNIONs them — so a wide walk is a wide query: `POST /traverse` bounds it by
 *    [EndpointSchema.pathCount] before it gets here;
 *  - the UNION runs with JIT off — the age arm's pool sets `jit = off` per
 *    connection ([AgeSession.connectionInitSql]): past `jit_above_cost` Postgres
 *    JIT-compiles every branch, ~12 ms each;
 *  - a list-membership filter (`n.id IN $mart`) is planned onto a sequential scan
 *    of the label — [walk] applies the mart in Kotlin over each path's unit ids;
 *  - no `SET r += $map` / `SET r = $map` / `SET r = row.props` ("SET clause expects
 *    a map"), but a map LITERAL built from parameters or `UNWIND` row fields works
 *    and replaces the whole map — `SET r = {edge_key: $ek, weight: $w, …}`.
 *    A re-relate drops what it omits (probed on docwh-postgres:18-0.11.1), and
 *    a `null` value in the literal leaves the key out;
 *  - `MERGE (n:L {id: $id})` with parameters works; `x IN $list` works; `MERGE`
 *    inside one `UNWIND` sees the rows before it (a node two rows share is one
 *    node, an edge identity two rows share is one edge) — but WHICH row's `SET`
 *    survives is not reliable (the earlier one did in a 61-row batch), so
 *    [relateAll] sends one edge per identity, the last.
 *
 * Labels and edge kinds are interpolated from closed sets (the label map, the
 * enum); every value travels as a parameter.
 */
class AgeGraphAdapter(
    private val session: AgeSession = AgeSession(),
) : GraphPort,
    GraphExport {
    override fun upsertNode(node: GraphNodeRef) {
        val (label, key) = labelOf(node)
        session.cypher("MERGE (n:$label {$key: \$k})", mapOf("k" to keyValue(node)))
    }

    override fun relate(
        from: GraphNodeRef,
        to: GraphNodeRef,
        kind: GraphEdgeKind,
        weight: Double,
        properties: Map<String, Any>,
    ) {
        val edge = GraphEdgeRef(from, to, kind, weight, properties)
        val (fl, fk) = labelOf(from)
        val (tl, tk) = labelOf(to)
        checkEdge(edge)
        // The edge identity is matched on `edge_key` ("" when keyless), so a keyless relate never
        // MERGEs onto a keyed edge; the whole map is written, so a re-relate drops
        // what it omits.
        val params =
            buildMap<String, Any?> {
                put("a", keyValue(from))
                put("b", keyValue(to))
                put("w", weight)
                put("ek", edgeKeyOf(edge))
                properties.forEach { (k, v) -> put("p_$k", v) }
            }
        session.cypher(
            "MERGE (a:$fl {$fk: \$a}) MERGE (b:$tl {$tk: \$b}) " +
                "MERGE (a)-[r:${kind.name} {$EDGE_KEY: \$ek}]->(b) SET r = ${mapLiteral("\$", properties.keys)}",
            params,
        )
    }

    /**
     * One `UNWIND` per `(kind, from label, to label)` and per [BATCH] rows: the group's property keys
     * are the union of its edges', and an edge without one passes `null`, which leaves the key out.
     */
    override fun relateAll(edges: List<GraphEdgeRef>) {
        edges.forEach(::checkEdge)
        val last = edges.associateBy { listOf(it.kind, keyValue(it.from), keyValue(it.to), edgeKeyOf(it)) }.values
        last.groupBy { Triple(it.kind, labelOf(it.from), labelOf(it.to)) }.forEach { (group, inGroup) ->
            val (kind, from, to) = group
            val keys = inGroup.flatMap { it.properties.keys }.toSortedSet()
            val query =
                "UNWIND \$rows AS row MERGE (a:${from.first} {${from.second}: row.a}) " +
                    "MERGE (b:${to.first} {${to.second}: row.b}) " +
                    "MERGE (a)-[r:${kind.name} {$EDGE_KEY: row.ek}]->(b) SET r = ${mapLiteral("row.", keys)}"
            inGroup.chunked(BATCH).forEach { chunk ->
                val rows =
                    chunk.map { e ->
                        buildMap<String, Any?> {
                            put("a", keyValue(e.from))
                            put("b", keyValue(e.to))
                            put("w", e.weight)
                            put("ek", edgeKeyOf(e))
                            keys.forEach { k -> put("p_$k", e.properties[k]) }
                        }
                    }
                session.cypher(query, mapOf("rows" to rows))
            }
        }
    }

    /** One `UNWIND … MATCH … DELETE` per `(kind, from label, to label)`; an identity that is not there matches nothing. */
    override fun unrelateAll(edges: List<GraphEdgeRef>) {
        edges.groupBy { Triple(it.kind, labelOf(it.from), labelOf(it.to)) }.forEach { (group, inGroup) ->
            val (kind, from, to) = group
            val query =
                "UNWIND \$rows AS row MATCH (a:${from.first} {${from.second}: row.a})" +
                    "-[r:${kind.name} {$EDGE_KEY: row.ek}]->(b:${to.first} {${to.second}: row.b}) DELETE r"
            inGroup.chunked(BATCH).forEach { chunk ->
                val rows = chunk.map { mapOf("a" to keyValue(it.from), "b" to keyValue(it.to), "ek" to edgeKeyOf(it)) }
                session.cypher(query, mapOf("rows" to rows))
            }
        }
    }

    /** One `UNWIND … MATCH … DETACH DELETE` per label and per [BATCH] ids; a concept is refused (they are shared). */
    override fun removeNodes(nodes: Collection<GraphNodeRef>) {
        nodes.map { it.normalized() }.distinct().groupBy { labelOf(it) }.forEach { (labelKey, group) ->
            val (label, key) = labelKey
            require(label != "Concept") { "a withdrawal never removes a concept node (they are shared)" }
            group.chunked(BATCH).forEach { chunk ->
                session.cypher(
                    "UNWIND \$ids AS k MATCH (n:$label {$key: k}) DETACH DELETE n",
                    mapOf("ids" to chunk.map { keyValue(it) }),
                )
            }
        }
    }

    /** Whether the endpoint schema ([EndpointSchema]) declares [edge] — what `migrateGraph` skips when it does not. */
    fun accepts(edge: GraphEdgeRef): Boolean {
        val from = LABELS[edge.from.kind]?.first ?: return false
        val to = LABELS[edge.to.kind]?.first ?: return false
        return (from to to) in ENDPOINTS.getValue(edge.kind)
    }

    override fun allNodes(): List<GraphNodeRef> =
        KINDS.keys.flatMap { label ->
            session
                .cypher(
                    "MATCH (n:$label) RETURN n",
                    columns = listOf("n"),
                ).map { nodeOf(it[0] as AgtypeValue.Vertex) }
        }

    override fun allEdges(): List<GraphEdgeRef> =
        ENDPOINTS.flatMap { (kind, pairs) ->
            pairs.flatMap { (from, to) ->
                session
                    .cypher(
                        "MATCH (a:$from)-[r:${kind.name}]->(b:$to) RETURN a, r, b",
                        columns = listOf("a", "r", "b"),
                    ).map { row ->
                        edgeOf(
                            nodeOf(row[0] as AgtypeValue.Vertex),
                            row[1] as AgtypeValue.Edge,
                            nodeOf(row[2] as AgtypeValue.Vertex),
                        )
                    }
            }
        }

    private fun checkEdge(edge: GraphEdgeRef) {
        val (fl, _) = labelOf(edge.from)
        val (tl, _) = labelOf(edge.to)
        require((fl to tl) in ENDPOINTS.getValue(edge.kind)) {
            "${edge.kind} is not declared from $fl to $tl — the walk would never follow it"
        }
        edge.properties.keys.forEach {
            require(PROPERTY.matches(it) && it !in RESERVED) { "invalid edge property name '$it'" }
        }
    }

    override fun neighbors(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> = oneHop(node, edges, outgoing = true)

    override fun incoming(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> = oneHop(node, edges, outgoing = false)

    /** Startup check: the graph, the `ag_catalog` grant and the pool's preamble are in place ([AgeSession.checkReady]). */
    fun checkReady() = session.checkReady()

    override fun upsertConcept(concept: GraphConcept) {
        session.cypher(
            "MERGE (c:Concept {qname: \$q}) SET c.kind = \$kind, c.status = \$status, c.snapshot_id = \$snap, c.labels = \$labels",
            mapOf(
                "q" to concept.qname,
                "kind" to concept.kind,
                "status" to concept.status,
                "snap" to concept.snapshotId,
                "labels" to concept.labels,
            ),
        )
    }

    /** The mirrored concept as stored on its node, or null. */
    fun concept(qname: String): GraphConcept? =
        session
            .cypher("MATCH (c:Concept {qname: \$q}) RETURN c", mapOf("q" to qname))
            .firstOrNull()
            ?.let { (it[0] as AgtypeValue.Vertex).properties }
            ?.let { p ->
                GraphConcept(
                    qname = qname,
                    kind = (p["kind"] as? AgtypeValue.Str)?.value ?: "",
                    labels =
                        (p["labels"] as? AgtypeValue.AMap)?.entries?.mapValues { (it.value as AgtypeValue.Str).value }
                            ?: emptyMap(),
                    status = (p["status"] as? AgtypeValue.Str)?.value ?: "",
                    snapshotId = (p["snapshot_id"] as? AgtypeValue.Str)?.value ?: "",
                )
            }

    override fun conceptEdges(kinds: Set<GraphEdgeKind>): List<GraphEdgeRef> =
        kinds
            .filter { ("Concept" to "Concept") in ENDPOINTS.getValue(it) }
            .flatMap { kind ->
                session
                    .cypher(
                        "MATCH (a:Concept)-[r:${kind.name}]->(b:Concept) RETURN a, r, b",
                        columns = listOf("a", "r", "b"),
                    ).map { row ->
                        edgeOf(
                            nodeOf(row[0] as AgtypeValue.Vertex),
                            row[1] as AgtypeValue.Edge,
                            nodeOf(row[2] as AgtypeValue.Vertex),
                        )
                    }
            }

    /** One `UNION` branch per path; each returns its length, and a node's distance is its shortest path's. */
    override fun reach(
        seeds: List<GraphNodeRef>,
        edges: Set<GraphEdgeKind>,
        hops: Int,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): Map<GraphNodeRef, Int> {
        if (seeds.isEmpty() || hops <= 0) return emptyMap()
        val kinds = if (edges.isEmpty()) GraphEdgeKind.entries.toSet() else edges
        val params = mutableMapOf<String, Any?>()
        val branches = mutableListOf<String>()
        seeds.groupBy { labelOf(it) }.entries.forEachIndexed { g, (labelKey, group) ->
            val (label, key) = labelKey
            params["s$g"] = group.map { keyValue(it) }
            EndpointSchema.paths(label, kinds, hops).forEach { steps ->
                val pattern = StringBuilder("(s:$label)")
                val units = mutableListOf<String>()
                val pages = mutableListOf<String>()
                steps.forEachIndexed { i, step ->
                    val d = i + 1
                    pattern.append(if (step.outgoing) "-[r$d:${step.kind}]->" else "<-[r$d:${step.kind}]-")
                    pattern.append("(n$d:${step.label})")
                    if (step.label == "Unit") units += "n$d.id"
                    if (step.label == "Page") pages += "n$d.id"
                }
                branches +=
                    "MATCH $pattern WHERE s.$key IN \$s$g RETURN n${steps.size} AS n, " +
                    "[${units.joinToString(", ")}] AS u, [${pages.joinToString(", ")}] AS p, ${steps.size} AS d"
            }
        }
        if (branches.isEmpty()) return emptyMap()
        val seedSet = seeds.toSet()
        // The mart filter runs HERE, over the unit and page ids each path passed through, not as
        // a Cypher `n.id IN $mart`: AGE plans that predicate onto a sequential scan of the
        // whole label (a 500-id list, ~36 ms per branch at 10k units — the spike's first cut
        // measured p95 187 ms filtered vs 33 ms unfiltered).
        val reached = linkedMapOf<GraphNodeRef, Int>()
        session
            .cypher(branches.joinToString(" UNION "), params, columns = listOf("n", "u", "p", "d"))
            .filter { row -> within(row[1], martUnitIds) && within(row[2], martPageIds) }
            .forEach { row ->
                val node = nodeOf(row[0] as AgtypeValue.Vertex)
                val d = (row[3] as AgtypeValue.Integer).value.toInt()
                if (node !in seedSet) reached.merge(node, d, ::minOf)
            }
        return reached
    }

    private fun oneHop(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
        outgoing: Boolean,
    ): List<GraphEdgeRef> {
        val (label, key) = labelOf(node)
        val kinds = if (edges.isEmpty()) GraphEdgeKind.entries.toSet() else edges
        // One typed, directed, labelled branch per declared endpoint (see the class doc on speed).
        val branches =
            kinds.flatMap { k ->
                ENDPOINTS.getValue(k).mapNotNull { (from, to) ->
                    when {
                        outgoing && from == label -> "MATCH (a:$label {$key: \$k})-[r:$k]->(b:$to) RETURN r, b"
                        !outgoing && to == label -> "MATCH (a:$label {$key: \$k})<-[r:$k]-(b:$from) RETURN r, b"
                        else -> null
                    }
                }
            }
        if (branches.isEmpty()) return emptyList()
        return session
            .cypher(
                branches.joinToString(" UNION ALL "),
                mapOf("k" to keyValue(node)),
                columns = listOf("r", "b"),
            ).map { row ->
                val other = nodeOf(row[1] as AgtypeValue.Vertex)
                if (outgoing) {
                    edgeOf(node, row[0] as AgtypeValue.Edge, other)
                } else {
                    edgeOf(other, row[0] as AgtypeValue.Edge, node)
                }
            }.distinct()
    }

    private fun edgeOf(
        from: GraphNodeRef,
        edge: AgtypeValue.Edge,
        to: GraphNodeRef,
    ) = GraphEdgeRef(
        from = from,
        to = to,
        kind = GraphEdgeKind.valueOf(edge.label),
        weight = (edge.properties["weight"]?.scalar() as? Number)?.toDouble() ?: 1.0,
        properties = edge.properties.filterKeys { it !in RESERVED }.mapValues { (_, v) -> requireNotNull(v.scalar()) },
    )

    companion object {
        /**
         * Node kind → (AGE label, key property): the schema's labels ([EndpointSchema.LABELS], `part`
         * read as a unit for one release), keyed by `id` — a concept by `qname`. A `Unit` vertex reads
         * back as `unit`.
         */
        private val LABELS =
            EndpointSchema.LABELS.mapValues { (kind, label) ->
                label to if (kind == GraphNodeRef.CONCEPT) "qname" else "id"
            }
        private val KINDS =
            mapOf(
                "Source" to "source",
                "Unit" to GraphNodeRef.UNIT,
                "Page" to "page",
                "Entity" to "entity",
                "Concept" to GraphNodeRef.CONCEPT,
            )
        private val PROPERTY = Regex("[a-z_][a-z0-9_]*")

        /** Rows per `UNWIND` statement of [relateAll] / [unrelateAll]. */
        private const val BATCH = 1_000

        /** The edge's identity ("" = keyless) — stored on every AGE edge, never returned as a property. */
        private const val EDGE_KEY = "edge_key"
        private val RESERVED = setOf("weight", EDGE_KEY)

        /** `{edge_key: <p>ek, weight: <p>w, k: <p>p_k, …}` — the whole edge map, [p] being `$` or `row.`. */
        private fun mapLiteral(
            p: String,
            keys: Collection<String>,
        ): String =
            (listOf("$EDGE_KEY: ${p}ek", "weight: ${p}w") + keys.map { "$it: ${p}p_$it" }).joinToString(", ", "{", "}")

        private fun edgeKeyOf(edge: GraphEdgeRef): String = edge.properties[EDGE_KEY_PROPERTY]?.toString() ?: ""

        /** Whether every id of the path's id list [ids] is in [mart] (null = unfiltered). */
        private fun within(
            ids: AgtypeValue,
            mart: Set<Long>?,
        ): Boolean = mart == null || (ids as AgtypeValue.AList).items.all { (it as AgtypeValue.Integer).value in mart }

        private fun labelOf(node: GraphNodeRef): Pair<String, String> =
            LABELS[node.kind] ?: throw IllegalArgumentException("no AGE label for node kind '${node.kind}'")

        private fun keyValue(node: GraphNodeRef): Any =
            if (node.kind ==
                GraphNodeRef.CONCEPT
            ) {
                requireNotNull(node.qname) { "concept node without qname" }
            } else {
                node.id
            }

        private fun nodeOf(v: AgtypeValue.Vertex): GraphNodeRef {
            val kind = KINDS[v.label] ?: error("unexpected AGE label '${v.label}'")
            return if (kind == GraphNodeRef.CONCEPT) {
                GraphNodeRef.concept((v.properties["qname"] as AgtypeValue.Str).value)
            } else {
                GraphNodeRef(kind, (v.properties["id"] as AgtypeValue.Integer).value)
            }
        }
    }
}
