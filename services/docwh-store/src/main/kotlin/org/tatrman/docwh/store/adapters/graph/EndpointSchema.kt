// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters.graph

/**
 * The graph's endpoint schema: which node labels each edge kind connects. Every arm keeps it — AGE
 * refuses an edge outside it and walks only along it ([paths]), and `POST /traverse` bounds a walk by it on every arm
 * alike ([pathCount]): the bound is the schema's, not one arm's.
 *
 * The Librarian edges as written today: IngestionService `CONTAINS`, PageLoadService `DERIVED_FROM`, `ABOUT` and the
 * page-to-page links of the [GraphEdgeKind.PAGE_LINK_KINDS], the annotation load's `MENTIONS`, the mirror's
 * `IS_A`/`INVOLVES`.
 */
object EndpointSchema {
    /** Node kind → label. `part` is the earlier name of a unit, accepted for one release. */
    val LABELS: Map<String, String> =
        mapOf(
            GraphNodeRef.SOURCE to "Source",
            GraphNodeRef.UNIT to "Unit",
            GraphNodeRef.PART to "Unit",
            GraphNodeRef.PAGE to "Page",
            "entity" to "Entity",
            GraphNodeRef.CONCEPT to "Concept",
        )

    private val PAGE_PAGE = "Page" to "Page"

    /** The labels each kind connects besides Page→Page; page links get the [GraphEdgeKind.PAGE_LINK_KINDS]. */
    private val NON_PAGE_ENDPOINTS: Map<GraphEdgeKind, List<Pair<String, String>>> =
        mapOf(
            GraphEdgeKind.CONTAINS to listOf("Source" to "Unit"),
            GraphEdgeKind.DERIVED_FROM to listOf("Page" to "Unit", "Page" to "Source"),
            GraphEdgeKind.MENTIONS to listOf("Unit" to "Concept", "Page" to "Entity"),
            GraphEdgeKind.ABOUT to listOf("Page" to "Concept"),
            GraphEdgeKind.IS_A to listOf("Concept" to "Concept"),
            GraphEdgeKind.INVOLVES to listOf("Concept" to "Concept"),
        )

    /** Which labels each edge kind connects, `from` to `to`. */
    val ENDPOINTS: Map<GraphEdgeKind, List<Pair<String, String>>> =
        GraphEdgeKind.entries.associateWith { k ->
            NON_PAGE_ENDPOINTS[k].orEmpty() + listOfNotNull(PAGE_PAGE.takeIf { k in GraphEdgeKind.PAGE_LINK_KINDS })
        }

    /** One directed hop of a walk path: along [kind], [outgoing] or not, arriving at a node labelled [label]. */
    data class Step(
        val kind: GraphEdgeKind,
        val outgoing: Boolean,
        val label: String,
    )

    /** Every directed labelled path of length 1..[hops] from [label] over [kinds] — AGE's walk is one branch each. */
    fun paths(
        label: String,
        kinds: Set<GraphEdgeKind>,
        hops: Int,
    ): List<List<Step>> {
        val out = mutableListOf<List<Step>>()
        var frontier = listOf(emptyList<Step>() to label)
        repeat(hops) {
            frontier =
                frontier.flatMap { (path, at) ->
                    kinds.flatMap { k ->
                        ENDPOINTS.getValue(k).flatMap { (from, to) ->
                            buildList {
                                if (from == at) add(path + Step(k, true, to) to to)
                                if (to == at) add(path + Step(k, false, from) to from)
                            }
                        }
                    }
                }
            out += frontier.map { it.first }
        }
        return out
    }

    /**
     * How many paths [paths] expands from a node of [kind] (a node kind, not a label) — counted per label and hop,
     * without building them. A kind with no label has none. From a page over every kind: 18 at 1 hop, 282 at 2,
     * 4 088 at 3.
     */
    fun pathCount(
        kind: String,
        kinds: Set<GraphEdgeKind>,
        hops: Int,
    ): Long {
        var frontier = mapOf((LABELS[kind] ?: return 0L) to 1L)
        var total = 0L
        repeat(hops) {
            val next = HashMap<String, Long>()
            frontier.forEach { (at, n) ->
                kinds.forEach { k ->
                    ENDPOINTS.getValue(k).forEach { (from, to) ->
                        if (from == at) next.merge(to, n, Long::plus)
                        if (to == at) next.merge(from, n, Long::plus)
                    }
                }
            }
            frontier = next
            total += next.values.sum()
        }
        return total
    }
}
