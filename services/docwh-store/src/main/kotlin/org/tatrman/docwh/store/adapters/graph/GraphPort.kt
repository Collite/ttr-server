// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.graph

/**
 * The wiki-graph plane (`EdgeKind`; on PostgreSQL the AGE graph
 * `docwh_graph`). The PRIMARY retrieval structure — the
 * graph leads, vector + keyword boost.
 *
 * Behind the Port, three arms keep one contract (`GraphPortContractSpec`):
 * `AgeGraphAdapter` (openCypher over JDBC on `docwh-pg`), the adjacency
 * tables `graph_nodes`/`graph_edges` (`ExposedGraphAdapter` — the rollback arm,
 * never dropped) and `InMemoryGraphAdapter` (test/memory). The postgres
 * profile picks one with `docwh.store.storage.graph = age | adjacency` (default
 * `adjacency` until the AGE arm is certified); `POST /admin/migrateGraph`
 * copies one arm into the other. Writes happen inside the caller's `Transactor`
 * (the four-plane fan-out for `CONTAINS`, the annotation load for `MENTIONS`).
 *
 * DX adds `Concept` nodes — the read-only mirror of cn concepts,
 * keyed by `qname` instead of a corpus id — `MENTIONS` edges carrying the
 * annotation's span, the mirrored `IS_A`/`INVOLVES` edges, and the concept-seeded
 * [walk].
 */
enum class GraphEdgeKind {
    CONTAINS, // Source → Unit (structural)
    DERIVED_FROM, // Page → Source/Unit (provenance)
    MENTIONS, // Page → Entity/Page; DX: Unit → Concept {annotation_id, span_unit_id, span_start, span_end, …}
    ABOUT, // Page → Concept
    RELATED, // Page ↔ Page
    SAME_AS, // Page ↔ Page
    CONTRADICTS, // Page ↔ Page
    IS_A, // Concept → Concept (DX, mirrored from cn)
    INVOLVES, // Concept → Concept (DX, mirrored from cn)
    ;

    companion object {
        /**
         * The kinds a page↔page link may carry (`PageLoadService`, and AGE's Page→Page
         * endpoints). A kind not listed — `IS_A`/`INVOLVES`, or any later one — is closed
         * to page links by default.
         */
        val PAGE_LINK_KINDS: Set<GraphEdgeKind> =
            setOf(CONTAINS, DERIVED_FROM, MENTIONS, ABOUT, RELATED, SAME_AS, CONTRADICTS)

        /** A page link's kind by name; unknown or not a [PAGE_LINK_KINDS] member → `RELATED`. */
        fun pageLink(name: String): GraphEdgeKind =
            entries.firstOrNull { it.name == name && it in PAGE_LINK_KINDS } ?: RELATED
    }
}

/**
 * A graph node. Corpus nodes are keyed by `(kind, id)`; a `concept` node is keyed
 * by its cn [qname] (id is 0) — build it with [concept]. The migration renamed the
 * `part` kind to `unit` together with the table (the AGE label was
 * already `Unit`): every adapter reads `part` as `unit` for one release
 * ([normalized]) and returns `unit`.
 */
data class GraphNodeRef(
    val kind: String, // "source" | "unit" | "page" | "entity" | "concept"
    val id: Long,
    val qname: String? = null, // set iff kind == "concept"
) {
    /** This node with the pre-DX kind `part` read as [UNIT]. */
    fun normalized(): GraphNodeRef = if (kind == PART) copy(kind = UNIT) else this

    companion object {
        const val CONCEPT = "concept"
        const val UNIT = "unit"
        const val PAGE = "page"
        const val SOURCE = "source"
        const val ENTITY = "entity"

        /** The pre-DX name of [UNIT], accepted on input for one release. */
        const val PART = "part"

        /** Every graph node kind, [PART] included (case-sensitive): what an input may name. */
        val KINDS: Set<String> = setOf(SOURCE, UNIT, PAGE, ENTITY, CONCEPT, PART)

        fun concept(qname: String): GraphNodeRef = GraphNodeRef(CONCEPT, 0, qname)
    }
}

data class GraphEdgeRef(
    val from: GraphNodeRef,
    val to: GraphNodeRef,
    val kind: GraphEdgeKind,
    val weight: Double = 1.0,
    /** Edge properties (`MENTIONS` carries the annotation's span). Values: String, Long, Double, Boolean. */
    val properties: Map<String, Any> = emptyMap(),
)

/** A mirrored cn concept (`Concept`); canon is the model text, this is a read copy. */
data class GraphConcept(
    val qname: String,
    val kind: String = "entity",
    val labels: Map<String, String> = emptyMap(),
    val status: String = "PROMOTED", // PROMOTED | CANDIDATE
    val snapshotId: String = "",
)

interface GraphPort {
    fun upsertNode(node: GraphNodeRef)

    /**
     * Idempotent edge upsert. An edge is identified by `(from, to, kind)` plus
     * its `annotation_id` property when present — two mentions of one concept in
     * one unit are two `MENTIONS` edges. A re-relate of the same identity
     * REPLACES its weight and properties: a property the earlier call set and
     * this one omits is gone.
     */
    fun relate(
        from: GraphNodeRef,
        to: GraphNodeRef,
        kind: GraphEdgeKind,
        weight: Double = 1.0,
        properties: Map<String, Any> = emptyMap(),
    )

    /**
     * [relate] for every edge of [edges], in one call — the same edges as one [relate] each,
     * the later one winning where two share an identity. AGE writes one `UNWIND` per
     * `(kind, from label, to label)` (~96k edges/s against 587 per statement).
     */
    fun relateAll(edges: List<GraphEdgeRef>) =
        edges.forEach { relate(it.from, it.to, it.kind, it.weight, it.properties) }

    /**
     * Remove the edges with the identities of [edges] ([EdgeIdentity]: weight and other
     * properties are not compared); an identity that is not there is skipped. Edges leave
     * the graph when the run of their annotations stops being active (`MENTIONS`,
     * `AnnotationLoadService`), when the model drops a concept's `IS_A`/`INVOLVES`
     * (`ConceptMirror`), and when `migrateGraph` makes its target a copy of its source.
     */
    fun unrelateAll(edges: List<GraphEdgeRef>)

    /**
     * A withdrawal: remove [nodes] and every edge that starts or ends at one of them, in this arm only. A node
     * that is not there is skipped. Concept nodes are never passed here: they are shared.
     */
    fun removeNodes(nodes: Collection<GraphNodeRef>)

    /** 1-hop out-edges from [node] whose kind is in [edges] (all kinds if empty). */
    fun neighbors(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef>

    /** 1-hop in-edges to [node] (reverse) — e.g. the pages that DERIVED_FROM a unit. */
    fun incoming(
        node: GraphNodeRef,
        edges: Set<GraphEdgeKind>,
    ): List<GraphEdgeRef>

    /** Upsert a mirrored concept node (keyed by qname; a second upsert updates it in place). */
    fun upsertConcept(concept: GraphConcept)

    /**
     * Every `Concept → Concept` edge of [kinds], one read per kind — the edges the concept mirror owns
     * (`IS_A`/`INVOLVES`), read once per refresh instead of once per concept.
     */
    fun conceptEdges(kinds: Set<GraphEdgeKind>): List<GraphEdgeRef>

    /** The nodes of [reach], for a caller that does not need their distance. */
    fun walk(
        seeds: List<GraphNodeRef>,
        edges: Set<GraphEdgeKind>,
        hops: Int,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): List<GraphNodeRef> = reach(seeds, edges, hops, martUnitIds, martPageIds).keys.toList()

    /**
     * The nodes reachable from [seeds] within [hops] edges of the given [edges]
     * kinds, edges walked in either direction (a concept seed reaches the units
     * that MENTION it), each with its least hop count from the seeds — what
     * `/traverse` keeps the nearest by when it caps its answer.
     * Seeds are not part of the result. With [martUnitIds] set, no path passes
     * through a unit outside the set, and with [martPageIds] set, none through a
     * page outside it: such a node is neither returned nor walked through, so the
     * walk never leaves the mart subgraph — a page `ABOUT` a concept that only
     * another mart's units mention stays out. `null`
     * leaves that kind unfiltered.
     */
    fun reach(
        seeds: List<GraphNodeRef>,
        edges: Set<GraphEdgeKind>,
        hops: Int,
        martUnitIds: Set<Long>?,
        martPageIds: Set<Long>?,
    ): Map<GraphNodeRef, Int>
}

/**
 * A graph arm that can list everything it holds — the reading side of `POST /admin/migrateGraph`
 * (`GraphMigrationService`). One list each: an admin copy at the benchmark corpus size (~70k edges) fits in memory.
 */
interface GraphExport {
    fun allNodes(): List<GraphNodeRef>

    fun allEdges(): List<GraphEdgeRef>
}

/** Edge identity shared by the adapters: `annotation_id` distinguishes parallel MENTIONS edges. */
internal const val EDGE_KEY_PROPERTY = "annotation_id"

/**
 * An edge's identity as every arm compares it ([GraphPort.relate], [GraphPort.unrelateAll]): the endpoints (a `part`
 * read as `unit`), the kind and the `annotation_id` key ("" when keyless) — never the weight or other properties.
 */
data class EdgeIdentity(
    val from: GraphNodeRef,
    val to: GraphNodeRef,
    val kind: GraphEdgeKind,
    val key: String,
) {
    companion object {
        fun of(edge: GraphEdgeRef): EdgeIdentity =
            EdgeIdentity(
                edge.from.normalized(),
                edge.to.normalized(),
                edge.kind,
                edge.properties[EDGE_KEY_PROPERTY]?.toString() ?: "",
            )
    }
}
