// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.adapters

import com.zaxxer.hikari.HikariDataSource
import io.kotest.core.annotation.Condition
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.Spec
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import java.io.File
import kotlin.reflect.KClass
import org.tatrman.docwh.store.adapters.age.AgeGraphAdapter
import org.tatrman.docwh.store.adapters.age.AgeSession
import org.tatrman.docwh.store.adapters.exposed.ExposedGraphAdapter
import org.tatrman.docwh.store.adapters.exposed.ExposedTransactor
import org.tatrman.docwh.store.adapters.graph.GraphEdgeKind
import org.tatrman.docwh.store.adapters.graph.GraphNodeRef
import org.tatrman.docwh.store.bench.GraphArm
import org.tatrman.docwh.store.bench.GraphArmBenchmark
import org.tatrman.docwh.store.bench.LoadStats
import org.tatrman.docwh.store.bench.SyntheticCorpus
import org.tatrman.docwh.store.bench.WalkStats

/** Opt-in: `-Pdocwh.store.bench=true` (minutes of load; never on the PR lane). */
@ApplyExtension(DocwhImageGate::class)
class BenchEnabled : Condition {
    override fun evaluate(kclass: KClass<out Spec>): Boolean = System.getProperty("docwh.store.bench") == "true"
}

/**
 * AGE vs adjacency at the benchmark corpus size (2 000 sources · 10 000 units ·
 * 300 concepts · 50 000 MENTIONS · 1 500 pages with ABOUT/DERIVED_FROM), loaded
 * through each adapter in transactions of 1 000 edges; then 200 concept-seeded
 * hop-2 walks under a 500-unit mart filter and 200 unfiltered, per arm and with /
 * without the vertex property indexes (V6_1). Prints a markdown table (and writes
 * it to `-Pdocwh.store.bench.out=<file>`).
 * `-Pdocwh.store.bench.scale=0.1` shrinks the corpus for a dry run (a Gradle property — `-D` never reaches the test JVM).
 */
@Tags("component")
@EnabledIf(BenchEnabled::class)
class AgeBenchmarkSpec :
    StringSpec({
        val pg = DocwhPg.container()
        lateinit var ds: HikariDataSource
        lateinit var tx: ExposedTransactor
        val scale = System.getProperty("docwh.store.bench.scale")?.toDouble() ?: 1.0
        val corpus =
            SyntheticCorpus(
                sources = (2_000 * scale).toInt(),
                units = (10_000 * scale).toInt(),
                concepts = (300 * scale).toInt().coerceAtLeast(10),
                mentions = (50_000 * scale).toInt(),
                pages = (1_500 * scale).toInt(),
            )
        val rows = mutableListOf<String>()

        beforeSpec {
            pg.start()
            DocwhPg.provision(pg)
            // V6 indexes graph_edges on both sides (the spike created the `to` side here); V6_1
            // creates the GIN vertex indexes
            val (d, db) = DocwhPg.appDatabase(pg)
            ds = d
            tx = ExposedTransactor(db)
        }
        afterSpec {
            val out = System.getProperty("docwh.store.bench.out")
            val report =
                buildString {
                    appendLine("corpus: $corpus")
                    appendLine()
                    appendLine("| arm | measurement | value |")
                    appendLine("|---|---|---|")
                    rows.forEach { appendLine(it) }
                }
            println(report)
            if (!out.isNullOrBlank()) File(out).writeText(report)
            ds.close()
            pg.stop()
        }

        fun load(
            arm: String,
            s: LoadStats,
        ) {
            rows +=
                "| $arm | load ${s.edges} edges (tx of 1 000) | ${s.millis} ms · ${"%.0f".format(
                    s.edgesPerSecond,
                )} edges/s |"
        }

        fun pairs(
            arm: String,
            s: LoadStats,
        ) {
            rows +=
                "| $arm | 1 000 upsertNode+relate in one tx | ${s.millis} ms · ${"%.2f".format(
                    s.millis / 1000.0,
                )} ms/pair |"
        }

        fun walk(
            arm: String,
            what: String,
            w: WalkStats,
        ) {
            rows +=
                "| $arm | $what (n=${w.walks}) | p50 ${"%.1f".format(
                    w.p50Ms,
                )} ms · p95 ${"%.1f".format(w.p95Ms)} ms · " +
                "max ${"%.1f".format(w.maxMs)} ms · mean result ${"%.1f".format(w.meanResultSize)} |"
        }

        /**
         * The widest walks `POST /traverse` lets through (`BrowseService.MAX_BRANCHES`): from a
         * concept over every kind at 3 hops (521 paths) and from a page at the default 2 hops (282), mart-filtered.
         */
        fun widest(
            arm: String,
            bench: GraphArmBenchmark,
        ) {
            val every = emptySet<GraphEdgeKind>()
            val concepts = bench.walks(corpus, n = 20, hops = 3, edges = every)
            walk(arm, "widest /traverse: concept, every kind, 3 hops", concepts)
            val pages =
                bench.walks(corpus, n = 20, edges = every) {
                    GraphNodeRef(GraphNodeRef.PAGE, corpus.pageId(it.nextInt(corpus.pages)))
                }
            walk(arm, "widest /traverse: page, every kind, 2 hops", pages)
        }

        "AGE arm: load, pairs, walks with and without the vertex property indexes" {
            val bench = GraphArmBenchmark(GraphArm.AGE, AgeGraphAdapter(AgeSession()), tx)
            load("age (indexed)", bench.load(corpus))
            pairs("age (indexed)", bench.pairs())
            bench.walks(corpus, n = 20, martSize = 500) // warm-up
            val f = bench.walks(corpus, martSize = 500)
            walk("age (indexed)", "hop-2 walk, 500-unit mart", f)
            walk("age (indexed)", "hop-2 walk, unfiltered", bench.walks(corpus, martSize = null))
            f.meanResultSize.toInt() shouldBeGreaterThan 0
            widest("age (indexed)", bench)

            ds.connection.use { c ->
                c.createStatement().use { st ->
                    for (idx in listOf(
                        "source",
                        "unit",
                        "page",
                        "concept",
                        "entity",
                    )) {
                        st.execute("DROP INDEX docwh_graph.idx_kg_${idx}_props")
                    }
                    st.execute("ANALYZE")
                }
            }
            walk("age (no vertex indexes)", "hop-2 walk, 500-unit mart", bench.walks(corpus, martSize = 500))
            walk("age (no vertex indexes)", "hop-2 walk, unfiltered", bench.walks(corpus, martSize = null))
            pairs("age (no vertex indexes)", bench.pairs(idBase = 9_100_000L))
        }

        "adjacency arm: load, pairs, walks" {
            val bench = GraphArmBenchmark(GraphArm.ADJACENCY, ExposedGraphAdapter(), tx)
            load("adjacency", bench.load(corpus))
            pairs("adjacency", bench.pairs())
            ds.connection.use { c -> c.createStatement().use { it.execute("ANALYZE") } }
            bench.walks(corpus, n = 20, martSize = 500) // warm-up
            walk("adjacency", "hop-2 walk, 500-unit mart", bench.walks(corpus, martSize = 500))
            walk("adjacency", "hop-2 walk, unfiltered", bench.walks(corpus, martSize = null))
            widest("adjacency", bench)
        }
    })
