// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.service.LegacyConceptWalk
import java.io.File

/**
 * The recall arms on `hartland-mini` (the RAG profile is a product, measured as one). Each arm loads
 * the pack's golden sections (each `<document>.expected.json` of `golden/mini-gold-v1`, exact NFC text) into a memory-profile store, in
 * the marts of `marts.yaml` with their retrieval profiles, embeds them with deterministic hashed bag-of-words vectors,
 * and asks `queries.yaml`'s twelve questions:
 *  - **v1** — one legacy chunk per section, no concepts;
 *  - **rag** — the RAG profile: the pack's `chunk-recursive` boundaries where the golden release has them (the two
 *    product sheets), a deterministic recursive split of the rest, as `Chunk`s of an ACTIVE run — no model, no concepts;
 *  - **graph** — the RAG profile plus the golden `Mention`s and the concept mirror from the pack's `model/`, the
 *    questions carrying their `expect.concepts` resolved by the test-only reference walk;
 *  - **items** — the graph arm plus the product sheets' mentions and the item every section of a sheet inherits.
 * The table is printed (and the numbers go in STATUS); the gate is graph-led recall@8 ≥ v1's.
 */
class RecallBenchmarkSpec :
    FunSpec({
        val embeddings = HartlandMini.embeddings
        val queries = HartlandMini.queries

        fun load(arm: String) = HartlandMini.load(arm)

        test("the recall arms on hartland-mini: graph-led recall@8 ≥ v1 recall@8; the RAG profile arm reported") {
            val bench = RecallBenchmark(k = 8)
            val reports =
                listOf("v1", "rag", "graph", "items").map { arm ->
                    val (c, goldIdOf) = load(arm)
                    val reference = LegacyConceptWalk(c)
                    val walked = arm == "graph" || arm == "items"
                    runBlocking {
                        bench.run(
                            arm,
                            c.contextOf(embeddings),
                            queries,
                            { goldIdOf[it] },
                            signalOf = if (walked) { query -> reference.signal(query) } else null,
                        )
                    }
                }
            val table = RecallBenchmark.table(reports)
            println("RecallBenchmark hartland-mini (mini-gold-v1, ${queries.size} questions)\n$table")
            reports.forEach { r ->
                r.outcomes.forEach { o ->
                    println(
                        "  ${r.arm} ${o.query.id} recall=${"%.2f".format(
                            o.recall,
                        )} rr=${"%.2f".format(o.reciprocalRank)} ${o.retrieved}",
                    )
                }
            }
            System.getProperty("docwh.store.bench.out")?.let {
                File(it).apply { parentFile?.mkdirs() }.writeText(
                    table + "\n",
                )
            }

            reports.map { it.outcomes.size }.toSet() shouldBe setOf(12)
            val (v1, _, graph, items) = reports
            v1.recallAtK shouldBeGreaterThan 0.0
            graph.recallAtK shouldBeGreaterThanOrEqual v1.recallAtK
            items.recallAtK shouldBeGreaterThanOrEqual graph.recallAtK
        }
    })
