// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.bench

import org.tatrman.docwh.store.TestCorpus
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.docwh.store.adapters.notebook.NewNotebook
import org.tatrman.docwh.store.embeddings.EmbedResult
import org.tatrman.docwh.store.embeddings.EmbeddingsPort
import org.tatrman.docparser.DocumentParser
import org.tatrman.docparser.IngestionConfig
import org.tatrman.docwh.store.retrieval.KeywordRecall
import org.tatrman.docwh.store.retrieval.VectorRecall
import org.tatrman.docparser.toParts

/**
 * The retrieval benchmark emits per-plane candidate counts +
 * latency on a reference mart (feeds `cost_hints`). Deterministic via an
 * injected clock.
 */
class RetrievalBenchmarkSpec :
    StringSpec({
        val embeddings =
            object : EmbeddingsPort {
                override suspend fun embed(texts: List<String>): EmbedResult =
                    EmbedResult(
                        texts.map { if (it.contains("synergy", true)) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) },
                        "f",
                        "1",
                        2,
                    )
            }
        val parser = DocumentParser(IngestionConfig(splitterParagraphMinLen = 1, splitterParagraphMaxLen = 200))

        "the benchmark reports candidates + latency per plane" {
            val c = TestCorpus()
            val relational = c.relational
            val fullText = c.fullText
            val notebooks = c.notebooks
            val graph = c.graph
            val vector = c.vector
            notebooks.create(NewNotebook("A", "Mart A", "u"))
            // a pre-0.11.11 v1 load (seeded in its stored shape, the store has no v1 path)
            c.seedV1(
                "A",
                parser
                    .parse(
                        "Quarterly synergy report.\n\nMore synergy detail here.".toByteArray(),
                        "text/plain",
                    ).toParts(),
                title = "A-doc",
            )
            runBlocking { c.seedPreM3Vectors(embeddings) } // a v1 load: the vectors a pre-0.11.11 store wrote

            // Monotone fake clock — each read advances 5ms, so latencies are positive + deterministic.
            var now = 0L
            val clock = {
                now += 5
                now
            }
            val bench =
                RetrievalBenchmark(
                    KeywordRecall(fullText, c.tx),
                    VectorRecall(vector, embeddings, c.tx),
                    graph,
                    relational,
                    notebooks,
                    c.tx,
                    clock,
                    GraphArm.MEMORY,
                )

            val report = runBlocking { bench.run("A", "synergy", k = 8, graphHops = 2) }
            report.planes.map { it.plane } shouldBe listOf("keyword", "vector", "graph")
            report.graphArm shouldBe GraphArm.MEMORY
            report.candidatesFor("keyword") shouldBe 2 // both "synergy" paragraphs match
            report.candidatesFor("vector") shouldBe 2
            report.graphWalkDepth shouldBe 2
            report.planes.all { it.latencyMs > 0 } shouldBe true
        }
    })
