// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.graph

import org.tatrman.docwh.store.tx.SnapshotStore

/**
 * In-memory adjacency graph — the wired test/memory profile and the documented
 * adjacency fallback. Implements [SnapshotStore] so `CONTAINS`
 * writes participate in the one-tx four-plane fan-out rollback. The production
 * plane is `AgeGraphAdapter` (openCypher over JDBC).
 */
class InMemoryGraphAdapter :
    GraphPort,
    GraphExport,
    SnapshotStore {
    private val nodes = linkedSetOf<GraphNodeRef>()
    private val edges = mutableListOf<GraphEdgeRef>()
    private val concepts = linkedMapOf<String, GraphConcept>()

    override fun upsertNode(node: GraphNodeRef) {
        nodes.add(node.normalized())
    }

    override fun relate(
        from: GraphNodeRef,
        to: GraphNodeRef,
        kind: GraphEdgeKind,
        weight: Double,
        properties: Map<String, Any>,
    ) {
        val from = from.normalized()
        val to = to.normalized()
        nodes.add(from)
        nodes.add(to)
        val key = properties[EDGE_KEY_PROPERTY]
        // an upsert: the same identity replaces weight + properties in place (AGE's MERGE … SET)
        val edge = GraphEdgeRef(from, to, kind, weight, properties)
        val i =
            edges.indexOfFirst {
                it.from == from && it.to == to && it.kind == kind && it.properties[EDGE_KEY_PROPERTY] == key
            }
        if (i >= 0) edges[i] = edge else edges.add(edge)
    }

    override fun unrelateAll(edges: List<GraphEdgeRef>) {
        edges.forEach { gone ->
            val from = gone.from.normalized()
            val to = gone.to.normalized()
            val key = gone.properties[EDGE_KEY_PROPERTY]
            this.edges.removeAll {
                it.from == from && it.to == to && it.kind == gone.kind && it.properties[EDGE_KEY_PROPERTY] == key
            }
        }
    }

    override fun removeNodes(nodes: Collection<GraphNodeRef>) {
        val gone = nodes.map { it.normalized() }.toSet()
        require(gone.none { it.kind == GraphNodeRef.CONCEPT }) {
            "a withdrawal never removes a concept node (they are shared)"
        }
        edges.removeAll { it.from in gone || it.to in gone }
        this.nodes.removeAll(gone)
    }

    override fun allNodes(): List<GraphNodeRef> = nodes.toList()

    override fun allEdges(): List<GraphEdgeRef> = edges.toList()

    override fun neighbors(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> =
        node.normalized().let { n ->
            this.edges.filter {
                it.from == n &&
                    (edges.isEmpty() || it.kind in edges)
            }
        }

    override fun incoming(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef> =
        node.normalized().let { n ->
            this.edges.filter {
                it.to == n &&
                    (edges.isEmpty() || it.kind in edges)
            }
        }

    override fun upsertConcept(concept: GraphConcept) {
        concepts[concept.qname] = concept
        nodes.add(GraphNodeRef.concept(concept.qname))
    }

    /** The mirrored concept, if upserted (test visibility; the AGE adapter keeps it on the node). */
    fun concept(qname: String): GraphConcept? = concepts[qname]

    override fun conceptEdges(kinds: Set<GraphEdgeKind>): List<GraphEdgeRef> =
        edges.filter { it.kind in kinds && it.from.kind == GraphNodeRef.CONCEPT && it.to.kind == GraphNodeRef.CONCEPT }

    /** A breadth-first walk: a node's distance is the level it is first reached at. */
    override fun reach(
        seeds: List<GraphNodeRef>,
        edges: Set<GraphEdgeKind>,
        hops: Int,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): Map<GraphNodeRef, Int> {
        val seedSet = seeds.map { it.normalized() }.toSet()
        val visited = LinkedHashMap<GraphNodeRef, Int>()
        seedSet.forEach { visited[it] = 0 }
        var frontier: Set<GraphNodeRef> = seedSet
        repeat(hops.coerceAtLeast(0)) { level ->
            val next = LinkedHashSet<GraphNodeRef>()
            for (node in frontier) {
                for (edge in this.edges) {
                    if (edges.isNotEmpty() && edge.kind !in edges) continue
                    val other =
                        when (node) {
                            edge.from -> edge.to
                            edge.to -> edge.from
                            else -> continue
                        }
                    if (other !in visited && inMart(other, martUnitIds, martPageIds)) next.add(other)
                }
            }
            if (next.isEmpty()) return visited.filterKeys { it !in seedSet }
            next.forEach { visited[it] = level + 1 }
            frontier = next
        }
        return visited.filterKeys { it !in seedSet }
    }

    override fun snapshot(): () -> Unit {
        val n = LinkedHashSet(nodes)
        val e = ArrayList(edges)
        val c = LinkedHashMap(concepts)
        return {
            nodes.clear()
            nodes.addAll(n)
            edges.clear()
            edges.addAll(e)
            concepts.clear()
            concepts.putAll(c)
        }
    }

    private fun inMart(
        node: GraphNodeRef,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): Boolean =
        when (node.kind) {
            GraphNodeRef.UNIT -> martUnitIds == null || node.id in martUnitIds
            GraphNodeRef.PAGE -> martPageIds == null || node.id in martPageIds
            else -> true
        }
}
