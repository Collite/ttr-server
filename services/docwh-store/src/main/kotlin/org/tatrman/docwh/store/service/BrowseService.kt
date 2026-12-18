// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.service

import org.tatrman.docwh.store.adapters.concept.ConceptPort
import org.tatrman.docwh.store.adapters.graph.EndpointSchema
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphEdgeRef
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.adapters.notebook.NotebookPort
import org.tatrman.docwh.store.adapters.relational.PageKey
import org.tatrman.docwh.store.adapters.relational.PageSummary
import org.tatrman.docwh.store.adapters.relational.RelationalPort
import org.tatrman.docwh.store.adapters.relational.UnitHead
import org.tatrman.docwh.store.corpus.ConceptRecord
import org.tatrman.docwh.store.corpus.PageRecord
import org.tatrman.docwh.store.tx.Transactor

/** A page with the units it was compiled from (`GET /pages/{id}`). */
data class PageView(
    val page: PageRecord,
    val derivedFromUnits: List<Long>,
)

/** One page of a mart's pages ([BrowseService.pages]); [next] is where the next page resumes, null on the last. */
data class PageListing(
    val pages: List<PageSummary>,
    val next: PageKey?,
)

/** The page size, shared by the two mart listings: absent (0) = [DEFAULT_LIMIT], at most [MAX_LIMIT]. */
object MartLists {
    const val DEFAULT_LIMIT = 100
    const val MAX_LIMIT = 200

    fun limitOf(requested: Int): Int = if (requested <= 0) DEFAULT_LIMIT else requested.coerceAtMost(MAX_LIMIT)
}

/** `POST /traverse` as the service takes it: start at a node id or at a concept, walk [edges] (empty = all). */
data class TraverseInput(
    val fromNodeId: Long?,
    val fromQname: String?,
    val edges: Set<GraphEdgeKind>,
    val hops: Int,
)

/** A node with its title and its least hop count from the walk's start ([distance] 0: the start itself). */
data class TitledNode(
    val node: GraphNodeRef,
    val title: String,
    val distance: Int = 0,
)

/** `POST /graph/reach`: the [concepts] to walk from, each over [edges] for [hops]. */
data class ReachInput(
    val concepts: List<String>,
    val edges: Set<GraphEdgeKind>,
    val hops: Int,
    /** Walk the mart's pages (to and through them); false fences them out, as the store's walk does. */
    val includePages: Boolean = true,
)

/**
 * What one concept reaches in the mart: the nearest [nodes] (at most [BrowseService.MAX_NODES]) with their distances,
 * and [directCount], its distance-1 non-concept neighbours — counted on the whole walk, before the cap.
 */
data class ConceptReachView(
    val concept: String,
    val nodes: List<Pair<GraphNodeRef, Int>>,
    val directCount: Int,
)

/** [nodeCount]: the walk's N (the mart's units, and pages when walked); null for the service identity's corpus walk. */
data class ReachView(
    val concepts: List<ConceptReachView>,
    val nodeCount: Long?,
    val notices: List<LoadNotice>,
)

/**
 * `TraverseResult`: the nodes reached (titled, at most [BrowseService.MAX_NODES]) and the edges among
 * them and the start.
 */
data class TraverseView(
    val start: TitledNode,
    val nodes: List<TitledNode>,
    val edges: List<GraphEdgeRef>,
    val notices: List<LoadNotice>,
)

/**
 * The browse surface: `GET /pages/{id}`, `POST /traverse`, `GET /concepts/{qname}`. A page is
 * visible iff it is a member of the caller's mart, a unit iff its source is, a source iff it is; anything else reads
 * as missing (`NotVisibleException`, a 404 — no existence oracle). A concept is vocabulary, model-wide: not mart
 * data, so `GET /concepts/{qname}` takes no mart.
 *
 * [traverse] walks `GraphPort.reach` with the mart's unit and page ids, so it never leaves the mart subgraph
 *; a concept start reaches the mart's units that mention it and the mart's pages about it. Nodes are
 * listed nearest first. It is bounded three ways, the same on every arm:
 *  - the walk's width: a walk the endpoint schema expands into more than [MAX_BRANCHES] directed labelled paths
 *    ([EndpointSchema.pathCount] — one `UNION` branch each on AGE) is refused, `400 traverse/too-wide`, before the
 *    walk runs — after the start's visibility check (an out-of-mart id stays a 404) and before the mart's unit ids
 *    are read: from a page over every kind that is 3 hops (4 088 paths), while 2 hops (282) and a
 *    concept or a unit at 3 (521, 359) pass;
 *  - the answer: at most [MAX_NODES] nodes, the nearest (least hops, then kind, id, qname), with
 *    `traverse/nodes-truncated`;
 *  - the edges among the nodes are read one node at a time, so past [EDGE_NODES] nodes they are left out, with
 *    `traverse/edges-omitted`.
 *
 * Titles come from one read per node kind: a unit's metadata `title` or the start of its trimmed text (never the
 * whole text), a page's or source's title, a concept's label.
 */
class BrowseService(
    private val relational: RelationalPort,
    private val notebooks: NotebookPort,
    private val graph: GraphPort,
    private val concepts: ConceptPort,
    private val transactor: Transactor,
) {
    fun page(
        id: Long,
        scope: ReadScope,
    ): PageView =
        transactor.read {
            // a page is visible iff the mart holds it: no unit ids needed
            val martPages =
                when (scope) {
                    ReadScope.Service -> null
                    is ReadScope.Mart -> {
                        if (notebooks.get(scope.notebookId) == null) throw NotebookNotFoundException(scope.notebookId)
                        notebooks.memberPageIds(scope.notebookId)
                    }
                }
            val page =
                relational.getPage(id)?.takeIf { martPages == null || id in martPages }
                    ?: throw NotVisibleException("page/not-found", "$id")
            val units =
                graph
                    .neighbors(GraphNodeRef(GraphNodeRef.PAGE, id), setOf(GraphEdgeKind.DERIVED_FROM))
                    .map { it.to }
                    .filter { it.kind == GraphNodeRef.UNIT }
                    .map { it.id }
                    .sorted()
            PageView(page, units)
        }

    /**
     * SC K-3 — one page of the mart's wiki pages, of [kind] when given, after [after]: at most
     * [MartLists.limitOf] of [limit], in kind · title · id order, with the key the next page resumes after (null on
     * the last). A listing is always one mart's — the service identity names one too; a mart that does not exist is
     * [NotebookNotFoundException].
     */
    fun pages(
        notebookId: String,
        kind: String?,
        after: PageKey?,
        limit: Int,
    ): PageListing =
        transactor.read {
            if (notebooks.get(notebookId) == null) throw NotebookNotFoundException(notebookId)
            val n = MartLists.limitOf(limit)
            val got = relational.pagesOfMart(notebookId, kind, after, n + 1)
            val page = got.take(n)
            PageListing(page, if (got.size > n) page.last().let { PageKey(it.kind, it.title, it.id) } else null)
        }

    fun concept(qname: String): ConceptRecord =
        transactor.read { concepts.get(qname) } ?: throw NotVisibleException("concept/not-found", qname)

    fun traverse(
        input: TraverseInput,
        scope: ReadScope,
    ): TraverseView =
        transactor.read {
            // the mart's sources and pages suffice to check the start; its unit ids are read for a walk that runs (R7)
            val mart = martOf(scope)
            val start = startOf(input, mart)
            refuseTooWide(start.kind, input.edges, input.hops)
            val units = mart?.let { relational.unitIdsOfSources(it.sources) }
            val walked = graph.reach(listOf(start), input.edges, input.hops, units, mart?.pages)
            val notices = mutableListOf<LoadNotice>()
            if (walked.size > MAX_NODES) {
                notices +=
                    LoadNotice(
                        "traverse/nodes-truncated",
                        "${walked.size} nodes reached; the nearest $MAX_NODES are listed — narrow edges or hops",
                    )
            }
            val kept = nearest(walked)
            val reached = kept.map { it.first }
            val titled = titled(listOf(start) + reached)
            val edges =
                if (reached.size > EDGE_NODES) {
                    notices +=
                        LoadNotice(
                            "traverse/edges-omitted",
                            "${reached.size} nodes listed; edges are listed up to $EDGE_NODES — narrow the walk",
                        )
                    emptyList()
                } else {
                    val among = (reached + start).toSet()
                    (reached + start)
                        .flatMap { graph.neighbors(it, input.edges) }
                        .filter { it.to in among }
                        .distinct()
                }
            TraverseView(
                titled.getValue(start),
                kept.map { (n, d) -> titled.getValue(n).copy(distance = d) },
                edges,
                notices,
            )
        }

    /**
     * `POST /graph/reach`: what each of [ReachInput.concepts] reaches in the mart, in one read —
     * each walked as a `traverse` from it would be ([GraphPort.reach] inside the mart's units and pages, [refuseTooWide]
     * before any walk, the [nearest] [MAX_NODES] with `traverse/nodes-truncated`), with its distance-1 non-concept
     * neighbour count over the whole walk: what an outside walker weighs the concept's specificity by.
     *
     * [ReachInput.includePages] fences the mart's pages as the store's own concept walk does: false walks
     * neither to nor through a page — for the service identity too, as `ContextService`'s `pageScope` is then empty. The
     * answer's [ReachView.nodeCount] is the walk's N — the mart's units, and its pages when they are walked — read from
     * the same sets the walk is fenced by; absent for the service identity's corpus walk (the store weighs nothing there).
     *
     * A concept the mirror does not hold reaches nothing and says so (`concept/not-found`, a WARNING) — as the store's
     * own concept walk, where an unknown id reaches nothing. More than [MAX_REACH_CONCEPTS] concepts is a 400.
     */
    fun reach(
        input: ReachInput,
        scope: ReadScope,
    ): ReachView {
        val asked = input.concepts.distinct()
        if (asked.size > MAX_REACH_CONCEPTS) {
            throw LoadRefusedException(
                400,
                "graph/too-many-concepts",
                "${asked.size} concepts asked; at most $MAX_REACH_CONCEPTS per call",
            )
        }
        return transactor.read {
            val mart = martOf(scope)
            refuseTooWide(GraphNodeRef.CONCEPT, input.edges, input.hops)
            val known = concepts.existing(asked)
            val units = mart?.let { relational.unitIdsOfSources(it.sources) }
            val pages = if (input.includePages) mart?.pages else emptySet()
            val notices = mutableListOf<LoadNotice>()
            val reached =
                asked.map { qname ->
                    if (qname !in known) {
                        notices += LoadNotice("concept/not-found", "$qname is no mirrored concept; it reaches nothing")
                        return@map ConceptReachView(qname, emptyList(), 0)
                    }
                    val walked = graph.reach(listOf(GraphNodeRef.concept(qname)), input.edges, input.hops, units, pages)
                    if (walked.size > MAX_NODES) {
                        notices +=
                            LoadNotice(
                                "traverse/nodes-truncated",
                                "$qname reaches ${walked.size} nodes; the nearest $MAX_NODES are listed — narrow " +
                                    "edges or hops",
                            )
                    }
                    ConceptReachView(
                        qname,
                        nearest(walked),
                        walked.count { (n, d) -> d == 1 && n.kind != GraphNodeRef.CONCEPT },
                    )
                }
            ReachView(reached, units?.let { it.size.toLong() + pages.orEmpty().size }, notices)
        }
    }

    /**
     * The width refusal both walks share: a walk from a [startKind] node over [edges] (empty = every
     * kind) for [hops] that the endpoint schema expands into more than [MAX_BRANCHES] directed labelled paths is
     * `400 traverse/too-wide`, before it runs. From a concept — every `/graph/reach` walk — it cannot fire at
     * [MAX_HOPS]: a concept over every kind at 3 hops is 521 paths (`EndpointSchemaSpec`); it is checked anyway, so the
     * two doors keep one bound if either limit moves.
     */
    private fun refuseTooWide(
        startKind: String,
        edges: Set<GraphEdgeKind>,
        hops: Int,
    ) {
        val branches = EndpointSchema.pathCount(startKind, edges.ifEmpty { GraphEdgeKind.entries.toSet() }, hops)
        if (branches > MAX_BRANCHES) {
            throw LoadRefusedException(
                400,
                "traverse/too-wide",
                "a $hops-hop walk from a $startKind over " +
                    (if (edges.isEmpty()) "every edge kind" else edges.joinToString { it.name }) +
                    " is $branches graph paths, at most $MAX_BRANCHES are walked — narrow edges or hops",
            )
        }
    }

    /** The nearest [MAX_NODES] of a walk with their distances: least hops, then kind, id, qname. */
    private fun nearest(walked: Map<GraphNodeRef, Int>): List<Pair<GraphNodeRef, Int>> =
        walked.entries
            .sortedWith(compareBy<Map.Entry<GraphNodeRef, Int>> { it.value }.thenBy(NODE_ORDER) { it.key })
            .take(MAX_NODES)
            .map { it.key to it.value }

    /** The mart's member sources and pages; null for the service identity. Its unit ids are read only to walk. */
    private data class Mart(
        val sources: Set<Long>,
        val pages: Set<Long>,
    )

    private fun martOf(scope: ReadScope): Mart? =
        when (scope) {
            ReadScope.Service -> null
            is ReadScope.Mart -> {
                if (notebooks.get(scope.notebookId) == null) throw NotebookNotFoundException(scope.notebookId)
                Mart(notebooks.memberSourceIds(scope.notebookId), notebooks.memberPageIds(scope.notebookId))
            }
        }

    /** The walk's start: a mirrored concept, or the unit, page or source the id names — inside the mart. */
    private fun startOf(
        input: TraverseInput,
        mart: Mart?,
    ): GraphNodeRef {
        input.fromQname?.let { qname ->
            concepts.get(qname) ?: throw NotVisibleException("concept/not-found", qname)
            return GraphNodeRef.concept(qname)
        }
        val id = requireNotNull(input.fromNodeId)
        relational.getUnit(id)?.let { unit ->
            if (mart == null || unit.sourceId in mart.sources) return GraphNodeRef(GraphNodeRef.UNIT, id)
        }
        relational.getPage(id)?.let {
            if (mart == null || id in mart.pages) return GraphNodeRef(GraphNodeRef.PAGE, id)
        }
        relational.getSource(id)?.let {
            if (mart == null || id in mart.sources) return GraphNodeRef(GraphNodeRef.SOURCE, id)
        }
        throw NotVisibleException("node/not-found", "$id")
    }

    /**
     * A title per node — a unit's metadata title or its text's start, a page's or source's title, a concept's label —
     * from one read per node kind.
     */
    private fun titled(nodes: List<GraphNodeRef>): Map<GraphNodeRef, TitledNode> {
        fun ids(kind: String) = nodes.filter { it.kind == kind }.map { it.id }
        val units = relational.unitHeads(ids(GraphNodeRef.UNIT), HEAD_CODE_POINTS).associateBy { it.id }
        val pages = relational.pageTitles(ids(GraphNodeRef.PAGE))
        val sources = relational.sourceTitles(ids(GraphNodeRef.SOURCE))
        val labels =
            concepts
                .byQnames(nodes.filter { it.kind == GraphNodeRef.CONCEPT }.mapNotNull { it.qname })
                .associate { it.qname to (it.labels["en"] ?: it.labels["cs"]) }
        return nodes.associateWith { n ->
            val title =
                when (n.kind) {
                    GraphNodeRef.UNIT -> units[n.id]?.let(::unitTitle)
                    GraphNodeRef.PAGE -> pages[n.id]
                    GraphNodeRef.SOURCE -> sources[n.id]
                    GraphNodeRef.CONCEPT -> labels[n.qname]
                    else -> null
                }
            TitledNode(n, title ?: n.qname ?: "${n.kind} ${n.id}")
        }
    }

    companion object {
        /** Past this many nodes listed, [traverse] lists no edges (one neighbour read per node). */
        const val EDGE_NODES = 200

        /** The most nodes [traverse] lists; past it, the nearest and `traverse/nodes-truncated`. */
        const val MAX_NODES = 500

        /**
         * The widest walk [traverse] runs, in directed labelled paths ([EndpointSchema.pathCount]): AGE sends one
         * `UNION` branch per path, each planned and run on its own.
         */
        const val MAX_BRANCHES = 600

        /** The deepest walk `POST /traverse` takes (the retrieval walk's own depth is 2). */
        const val MAX_HOPS = 3

        /** The most concepts one `POST /graph/reach` walks from. */
        const val MAX_REACH_CONCEPTS = 100

        private const val TITLE_CODE_POINTS = 80

        /** The trimmed text a unit title is cut from: one code point past the title says there is more (R6). */
        private const val HEAD_CODE_POINTS = TITLE_CODE_POINTS + 1

        private val NODE_ORDER = compareBy<GraphNodeRef>({ it.kind }, { it.id }, { it.qname })

        /** The metadata title, else the trimmed text — its first [TITLE_CODE_POINTS] and "…" when it is longer. */
        private fun unitTitle(unit: UnitHead): String {
            unit.title?.takeIf { it.isNotBlank() }?.let { return it }
            val head = unit.textHead
            return if (head.codePointCount(0, head.length) <= TITLE_CODE_POINTS) {
                head
            } else {
                head.substring(0, head.offsetByCodePoints(0, TITLE_CODE_POINTS)) + "…"
            }
        }
    }
}
