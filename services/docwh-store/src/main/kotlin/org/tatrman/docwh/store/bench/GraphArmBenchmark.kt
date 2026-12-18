// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import org.tatrman.docwh.store.adapters.graph.GraphConcept
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.adapters.graph.GraphPort
import org.tatrman.docwh.store.tx.Transactor
import java.util.Random

/** Which graph plane a benchmark (or a retrieval report) ran on — `docwh.store.storage.graph`. */
enum class GraphArm { AGE, ADJACENCY, MEMORY }

/**
 * A synthetic corpus at the benchmark corpus size: sources CONTAIN units,
 * units MENTION concepts (one edge per annotation), pages are ABOUT concepts and
 * DERIVED_FROM units. Deterministic from [seed]; ids are disjoint per kind.
 */
data class SyntheticCorpus(
    val sources: Int = 2_000,
    val units: Int = 10_000,
    val concepts: Int = 300,
    val mentions: Int = 50_000,
    val pages: Int = 1_500,
    val seed: Long = 42,
) {
    fun sourceId(i: Int): Long = 1_000_000L + i

    fun unitId(i: Int): Long = 2_000_000L + i

    fun pageId(i: Int): Long = 3_000_000L + i

    fun conceptQname(i: Int): String = "cn.Synthetic$i"

    /** Every edge of the corpus, in load order (structure first, then mentions, then pages). */
    fun edges(): List<SyntheticEdge> {
        val rnd = Random(seed)
        val out = ArrayList<SyntheticEdge>(units + mentions + pages * 5)
        for (u in 0 until units) {
            out +=
                SyntheticEdge(
                    GraphNodeRef("source", sourceId(u % sources)),
                    GraphNodeRef(GraphNodeRef.UNIT, unitId(u)),
                    GraphEdgeKind.CONTAINS,
                )
        }
        for (m in 0 until mentions) {
            val unit = GraphNodeRef(GraphNodeRef.UNIT, unitId(rnd.nextInt(units)))
            val concept = GraphNodeRef.concept(conceptQname(rnd.nextInt(concepts)))
            out +=
                SyntheticEdge(
                    unit,
                    concept,
                    GraphEdgeKind.MENTIONS,
                    mapOf(
                        "annotation_id" to 5_000_000L + m,
                        "span_start" to rnd.nextInt(400).toLong(),
                        "span_end" to 400L + rnd.nextInt(40),
                        "confidence" to (50 + rnd.nextInt(50)) / 100.0,
                        "producer" to "synthetic",
                    ),
                )
        }
        for (p in 0 until pages) {
            val page = GraphNodeRef("page", pageId(p))
            repeat(1 + rnd.nextInt(2)) {
                out +=
                    SyntheticEdge(page, GraphNodeRef.concept(conceptQname(rnd.nextInt(concepts))), GraphEdgeKind.ABOUT)
            }
            repeat(2 + rnd.nextInt(3)) {
                out +=
                    SyntheticEdge(
                        page,
                        GraphNodeRef(GraphNodeRef.UNIT, unitId(rnd.nextInt(units))),
                        GraphEdgeKind.DERIVED_FROM,
                    )
            }
        }
        return out
    }
}

data class SyntheticEdge(
    val from: GraphNodeRef,
    val to: GraphNodeRef,
    val kind: GraphEdgeKind,
    val properties: Map<String, Any> = emptyMap(),
)

data class LoadStats(
    val edges: Int,
    val millis: Long,
) {
    val edgesPerSecond: Double get() = if (millis == 0L) Double.POSITIVE_INFINITY else edges * 1000.0 / millis
}

data class WalkStats(
    val walks: Int,
    val p50Ms: Double,
    val p95Ms: Double,
    val maxMs: Double,
    val meanResultSize: Double,
)

/**
 * The graph-arm benchmark harness: load a [SyntheticCorpus] through a [GraphPort]
 * in transactions of [batch] edges, then time concept-seeded hop-[hops] walks. A
 * wall-clock harness like [RetrievalBenchmark] (not JMH); the clock is injected.
 */
class GraphArmBenchmark(
    val arm: GraphArm,
    private val graph: GraphPort,
    private val tx: Transactor,
    private val clockNanos: () -> Long = System::nanoTime,
) {
    fun load(
        corpus: SyntheticCorpus,
        batch: Int = 1_000,
    ): LoadStats {
        val t0 = clockNanos()
        tx.inTransaction {
            for (c in 0 until corpus.concepts) {
                graph.upsertConcept(
                    GraphConcept(corpus.conceptQname(c), snapshotId = "synthetic"),
                )
            }
        }
        val edges = corpus.edges()
        edges.chunked(batch).forEach { chunk ->
            tx.inTransaction { chunk.forEach { graph.relate(it.from, it.to, it.kind, properties = it.properties) } }
        }
        return LoadStats(edges.size, (clockNanos() - t0) / 1_000_000)
    }

    /** [n] single `upsertNode` + `relate` pairs inside ONE transaction — the load-path cost per edge. */
    fun pairs(
        n: Int = 1_000,
        idBase: Long = 9_000_000L,
    ): LoadStats {
        val t0 = clockNanos()
        tx.inTransaction {
            for (i in 0 until n) {
                val unit = GraphNodeRef(GraphNodeRef.UNIT, idBase + i)
                graph.upsertNode(unit)
                graph.relate(GraphNodeRef("source", idBase), unit, GraphEdgeKind.CONTAINS)
            }
        }
        return LoadStats(n, (clockNanos() - t0) / 1_000_000)
    }

    fun walks(
        corpus: SyntheticCorpus,
        n: Int = 200,
        martSize: Int? = 500,
        hops: Int = 2,
        edges: Set<GraphEdgeKind> = setOf(GraphEdgeKind.MENTIONS, GraphEdgeKind.ABOUT, GraphEdgeKind.DERIVED_FROM),
        seed: Long = 7,
        /** The walk's start: a random concept by default (the benchmark also times pages). */
        start: (Random) -> GraphNodeRef = { GraphNodeRef.concept(corpus.conceptQname(it.nextInt(corpus.concepts))) },
    ): WalkStats {
        val rnd = Random(seed)
        val times = DoubleArray(n)
        var results = 0L
        repeat(n) { i ->
            val from = start(rnd)
            val mart = martSize?.let { size -> (0 until size).map { corpus.unitId(rnd.nextInt(corpus.units)) }.toSet() }
            val t0 = clockNanos()
            // The benchmark setup: a unit mart, pages unfiltered (a page mart is one more id list per path)
            val walked = tx.inTransaction { graph.walk(listOf(from), edges, hops, mart, null) }
            times[i] = (clockNanos() - t0) / 1_000_000.0
            results += walked.size
        }
        times.sort()
        return WalkStats(n, percentile(times, 0.50), percentile(times, 0.95), times.last(), results.toDouble() / n)
    }

    private fun percentile(
        sorted: DoubleArray,
        p: Double,
    ): Double = sorted[((sorted.size - 1) * p).toInt()]
}
