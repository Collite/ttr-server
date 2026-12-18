// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.pgmq.Queues
import java.util.PriorityQueue

/** A dependency: [to] reads [type] (as [to] writes it in `consumes`) from what [from] produces. */
data class Edge(
    val from: String,
    val to: String,
    val type: String,
)

/**
 * A feed's processing graph (R-4: edges from `consumes`/`produces`). Built by [of], which
 * refuses, with the rule's slug:
 * - `graph/unknown-family` — the feed (or a `mirror_of`) names a family the pack has no manifest for;
 * - `manifest/retrieval-kind` — a `kind: rerank` family in a feed (a retrieval-time slot, named in a mart's profile);
 * - `graph/two-primaries` — two `role: primary` producers of one type (`Mention[item]` and `Mention` overlap;
 *   `Mention[item]` and `Mention[person]` do not). A second producer of a producer-bound type (`Chunk`) is legal:
 *   its consumers name their producer (`Chunk[chunk-recursive]`);
 * - `graph/two-refiners` — two families refine one type, so their order is undefined;
 * - `graph/ambiguous-producer` — an unselected `Chunk` consume with two producers;
 * - `graph/no-producer` — a consumed type, or a type a `when:` reads, that nothing in the feed produces (its input
 *   would stay empty for ever, the predicate could never see it), or a producer selector that names a family not
 *   producing the type;
 * - `graph/cycle` — the path of the cycle named;
 * - `graph/queue-name` — a planned family whose `work_<family>`/`_hi` queue is not a valid pgmq name (47 characters
 *   at most) or collides with another family's — docwh-pipeline's own kinds included, which ride the same queues.
 *
 * Who supplies a consumed type: the `primary` and `residual` producers. A `mentor` or `auditor` runs `SHADOW` and
 * never gates a successor; a `retired` family runs nowhere — they get inbound edges (or none) and no outbound.
 *
 * **Refinement.** A family that consumes a type and re-emits it (`link-mentions`: `Mention[item]` →
 * linked `Mention[item]`) refines it. It is not a second primary and its self-read is not a cycle: it reads the
 * type from the other producers, and every other consumer of the type reads it from the refiner, so the linked
 * mentions are what `normalize-review` and `compile` wait for. A refiner replaces only the producers whose output it
 * refines: a consumer of a bare `Mention` reads `Mention[item]` from `link-mentions` and `Mention[person]` from its
 * own producer, which `link-mentions` never reads.
 *
 * [processors] are in topological order, ties broken by the feed's own order (deterministic: the same pack renders
 * the same plan).
 */
class ProcessingGraph private constructor(
    val feed: String,
    val processors: List<ProcessorDef>,
    val edges: List<Edge>,
    val registryVersion: String,
    private val sources: Map<String, Map<String, List<String>>>,
    private val whenSources: Map<String, Map<String, List<String>>>,
) {
    /** The families [family] reads each of its `consumes` entries from (as written → families). */
    fun sourcesOf(family: String): Map<String, List<String>> = sources[family].orEmpty()

    /**
     * The families producing each type [family]'s `when:` reads (as written → families), resolved as `consumes` is —
     * the refiner preferred, a producer selector honoured. Not edges of the graph: the planner waits for them before
     * it evaluates the predicate.
     */
    fun whenSourcesOf(family: String): Map<String, List<String>> = whenSources[family].orEmpty()

    /** `work_<family>` + `_hi` for every family a worker hosts (docwh-pipeline's own kinds run in-process). */
    fun queues(): List<String> =
        processors
            .filter { it.host != KindHosts.PIPELINE && it.role != "retired" }
            .flatMap { listOf(Queues.work(it.family), Queues.work(it.family, hi = true)) }

    /**
     * One line per family in topological order — `family@version kind host role unit=… when=… ⟵ [consumes] ⟶
     * [produces]` — then the edges, `from → to [type]`, in the same order.
     */
    fun renderPlan(): String =
        buildString {
            append("feed ").append(feed).append('\n')
            for (p in processors) {
                val m = p.manifest
                append(m.family).append('@').append(m.version)
                append(' ')
                    .append(m.kind)
                    .append(' ')
                    .append(m.host)
                    .append(' ')
                    .append(m.role)
                append(" unit=").append(m.graph.unit)
                append(" when=").append(if (m.graph.whenExpr.isBlank()) "always" else "\"${m.graph.whenExpr}\"")
                m.mirrorOf?.let { append(" mirror_of=").append(it) }
                append(" ⟵ ").append(m.graph.consumes.joinToString(", ", "[", "]"))
                append(" ⟶ ").append(m.graph.produces.joinToString(", ", "[", "]"))
                append('\n')
            }
            append("\nedges\n")
            for (e in edges) {
                append(e.from)
                    .append(" → ")
                    .append(e.to)
                    .append(" [")
                    .append(e.type)
                    .append("]\n")
            }
        }

    companion object {
        private val SUPPLIERS = setOf("primary", "residual")

        fun of(
            feed: String,
            families: List<String>,
            defs: Map<String, ProcessorDef>,
            registry: TypeRegistry,
        ): ProcessingGraph {
            val members =
                families.map { f ->
                    defs[f]
                        ?: throw PackRefusedException(
                            "graph/unknown-family",
                            "pack.yaml",
                            "feed $feed names '$f', which has no manifest",
                        )
                }
            for (p in members) {
                if (p.manifest.kind == KindHosts.RERANK) {
                    throw PackRefusedException(
                        "manifest/retrieval-kind",
                        p.manifest.file,
                        "feed $feed names '${p.family}', a rerank: a retrieval-time slot (a mart's retrieval_profile), not a step",
                    )
                }
                p.manifest.mirrorOf?.let { mirror ->
                    if (mirror !in families) {
                        throw PackRefusedException(
                            "graph/unknown-family",
                            p.manifest.file,
                            "mirror_of '$mirror' is not in feed $feed",
                        )
                    }
                }
            }
            checkProducers(feed, members)

            val index = families.withIndex().associate { (i, f) -> f to i }
            val edges = mutableListOf<Edge>()
            val sources = mutableMapOf<String, Map<String, List<String>>>()
            val whenSources = mutableMapOf<String, Map<String, List<String>>>()
            for (c in members) {
                if (c.role == "retired") continue
                val bySource = linkedMapOf<String, List<String>>()
                for (ref in c.consumes) {
                    val from = suppliersOf(feed, c, ref, members)
                    bySource[ref.written] = from
                    from.forEach { edges += Edge(it, c.family, ref.written) }
                }
                sources[c.family] = bySource
                val byWhen = linkedMapOf<String, List<String>>()
                for (ref in c.whenTypes) byWhen[ref.written] = suppliersOf(feed, c, ref, members, "'s when: reads")
                if (byWhen.isNotEmpty()) whenSources[c.family] = byWhen
            }
            val order = topological(feed, members.map { it.family }, edges, index)
            val rank = order.withIndex().associate { (i, f) -> f to i }
            val sortedEdges = edges.distinct().sortedWith(compareBy({ rank[it.from] }, { rank[it.to] }, { it.type }))
            checkQueues(members)
            return ProcessingGraph(
                feed,
                order.map { defs.getValue(it) },
                sortedEdges,
                registry.version,
                sources,
                whenSources,
            )
        }

        /** `graph/two-primaries` and `graph/two-refiners`, over every pair of suppliers of overlapping types. */
        private fun checkProducers(
            feed: String,
            members: List<ProcessorDef>,
        ) {
            val primaries = members.filter { it.role == "primary" }
            for ((i, a) in primaries.withIndex()) {
                for (b in primaries.drop(i + 1)) {
                    for (pa in a.produces.filter { !it.byProducer }) {
                        val pb = b.produces.firstOrNull { !it.byProducer && pa.overlaps(it) } ?: continue
                        val ra = a.refines(pa)
                        val rb = b.refines(pb)
                        if (ra && rb) {
                            throw PackRefusedException(
                                "graph/two-refiners",
                                b.manifest.file,
                                "${a.family} and ${b.family} both refine ${pa.written} in feed $feed: their order is undefined",
                            )
                        }
                        if (!ra && !rb) {
                            throw PackRefusedException(
                                "graph/two-primaries",
                                b.manifest.file,
                                "${a.family} and ${b.family} are both primary producers of ${pa.written}/${pb.written} in feed $feed",
                            )
                        }
                    }
                }
            }
        }

        /** The families [c] reads [ref] from (the refiner of the type when there is one, see the class KDoc). */
        private fun suppliersOf(
            feed: String,
            c: ProcessorDef,
            ref: TypeRef,
            members: List<ProcessorDef>,
            reads: String = " consumes",
        ): List<String> {
            val producers =
                members.filter { p ->
                    p !== c &&
                        p.role in SUPPLIERS &&
                        p.produces.any { ref.overlaps(it) } &&
                        (!ref.byProducer || ref.selector == null || p.family == ref.selector)
                }
            val from =
                if (c.refines(ref)) {
                    producers.filter { !it.refines(ref) }
                } else {
                    val refiners = producers.filter { it.refines(ref) }
                    refiners +
                        producers.filter { p -> p !in refiners && refiners.none { r -> r.readsOutputOf(p, ref) } }
                }
            if (from.isEmpty()) {
                val why =
                    if (ref.byProducer &&
                        ref.selector != null
                    ) {
                        "'${ref.selector}' does not produce ${ref.name}"
                    } else {
                        "nothing produces it"
                    }
                throw PackRefusedException(
                    "graph/no-producer",
                    c.manifest.file,
                    "${c.family}$reads ${ref.written} in feed $feed, but $why",
                )
            }
            if (ref.byProducer && ref.selector == null && from.size > 1) {
                throw PackRefusedException(
                    "graph/ambiguous-producer",
                    c.manifest.file,
                    "${c.family}$reads ${ref.written}, which ${from.joinToString()} all produce: name one (${ref.name}[<family>])",
                )
            }
            return from.map { it.family }
        }

        /**
         * Whether this family reads [p]'s output of the type [ref] asks about — a `consumes` entry overlapping an output
         * of [p] that [ref] overlaps too (another type [p] also emits, which this family reads, does not
         * make it [p]'s refiner for [ref]).
         */
        private fun ProcessorDef.readsOutputOf(
            p: ProcessorDef,
            ref: TypeRef,
        ): Boolean = p.produces.any { out -> ref.overlaps(out) && consumes.any { c -> c.overlaps(out) } }

        private fun topological(
            feed: String,
            families: List<String>,
            edges: List<Edge>,
            index: Map<String, Int>,
        ): List<String> {
            val out = edges.groupBy({ it.from }, { it.to }).mapValues { (_, v) -> v.distinct() }
            findCycle(families, out)?.let { cycle ->
                throw PackRefusedException("graph/cycle", null, "feed $feed: ${cycle.joinToString(" → ")}")
            }
            val indegree = families.associateWith { 0 }.toMutableMap()
            out.values.flatten().forEach { indegree[it] = indegree.getValue(it) + 1 }
            val ready = PriorityQueue<String>(compareBy { index.getValue(it) })
            indegree.filterValues { it == 0 }.keys.forEach(ready::add)
            val order = mutableListOf<String>()
            while (ready.isNotEmpty()) {
                val f = ready.poll()
                order += f
                for (t in out[f].orEmpty()) {
                    indegree[t] = indegree.getValue(t) - 1
                    if (indegree.getValue(t) == 0) ready += t
                }
            }
            return order
        }

        /** The first cycle a depth-first walk in feed order meets, as a closed path (`a → b → a`), or null. */
        private fun findCycle(
            families: List<String>,
            out: Map<String, List<String>>,
        ): List<String>? {
            val state = mutableMapOf<String, Int>() // 1 = on the path, 2 = done
            val path = ArrayDeque<String>()

            fun visit(f: String): List<String>? {
                state[f] = 1
                path.addLast(f)
                for (t in out[f].orEmpty()) {
                    when (state[t]) {
                        1 -> return path.drop(path.indexOf(t)) + t
                        null -> visit(t)?.let { return it }
                    }
                }
                path.removeLast()
                state[f] = 2
                return null
            }
            for (f in families) if (state[f] == null) visit(f)?.let { return it }
            return null
        }

        private fun checkQueues(members: List<ProcessorDef>) {
            val seen = mutableMapOf<String, String>()
            for (p in members.filter { it.role != "retired" }) {
                for (hi in listOf(false, true)) {
                    val q =
                        try {
                            Queues.work(p.family, hi)
                        } catch (e: IllegalArgumentException) {
                            throw PackRefusedException(
                                "graph/queue-name",
                                p.manifest.file,
                                e.message ?: "invalid queue name",
                            )
                        }
                    seen.put(q, p.family)?.let { other ->
                        if (other != p.family) {
                            throw PackRefusedException(
                                "graph/queue-name",
                                p.manifest.file,
                                "queue $q is both $other's and ${p.family}'s",
                            )
                        }
                    }
                }
            }
        }
    }
}
