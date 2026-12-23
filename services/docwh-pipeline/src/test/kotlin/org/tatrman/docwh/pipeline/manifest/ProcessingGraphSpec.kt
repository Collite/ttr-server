// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.tatrman.docwh.pipeline.manifest.TestPack.cloneFamily
import org.tatrman.docwh.pipeline.manifest.TestPack.edit

/**
 * The processing graph: edges from `consumes`/`produces`, selectors, refinement, the
 * producer rules, cycles, topological order, the render plan and the queues.
 */
class ProcessingGraphSpec :
    StringSpec({
        val extract = TestPack.pack.feeds.getValue("mini-extract")
        val rag = TestPack.pack.feeds.getValue("mini-rag")

        "renderPlan(mini-extract) is the golden, written by hand" {
            val golden =
                ProcessingGraphSpec::class.java
                    .getResource(
                        "/golden/mini-extract.render-plan.txt",
                    )!!
                    .readText()
            extract.renderPlan() shouldBe golden
        }

        "a Chunk selector binds to its producer family; a Mention selector to the kind" {
            extract.sourcesOf("embed-chunks") shouldBe mapOf("Chunk[chunk-recursive]" to listOf("chunk-recursive"))
            extract.edges shouldNotContain Edge("chunk-sentence", "embed-chunks", "Chunk[chunk-recursive]")
            // two Chunk producers in one feed are legal: their consumers name one
            rag.processors.count { p -> p.produces.any { it.name == "Chunk" } } shouldBe 2
        }

        "a refiner reads the type from its producer, and every other consumer reads it from the refiner" {
            extract.sourcesOf("link-mentions") shouldBe mapOf("Mention[item]" to listOf("cz-mentions"))
            extract.sourcesOf("normalize-review").getValue("Mention[item]") shouldBe listOf("link-mentions")
            extract.sourcesOf("compile").getValue("Mention[item]") shouldBe listOf("link-mentions")
        }

        "a mentor reads its inputs and gates nobody" {
            extract.edges.filter { it.from in setOf("llm-mentions", "review-extract") } shouldBe emptyList()
            extract.sourcesOf("consolidate-review") shouldBe mapOf("Statement[review]" to listOf("normalize-review"))
            extract.edges shouldContain Edge("classify-sections", "llm-mentions", "SectionKind")
        }

        "the order is topological whatever the feed's order, ties in feed order" {
            // the PX feed lists its families in a valid order, so the order is the feed's
            extract.processors.map { it.family } shouldBe
                listOf(
                    "split",
                    "chunk-recursive",
                    "chunk-sentence",
                    "lemmatize",
                    "embed-chunks",
                    "import",
                    "classify-sections",
                    "cz-mentions",
                    "llm-mentions",
                    "link-mentions",
                    "normalize-review",
                    "review-extract",
                    "consolidate-review",
                    "records-review",
                    "compile",
                )
            val shuffled =
                TestPack.copy().edit("pack.yaml") {
                    it
                        .replace(
                            "  mini-extract:\n    - split\n",
                            "  mini-extract:\n    - compile\n    - records-review\n    - split\n",
                        ).replace("    - records-review\n    - compile\n", "")
                }
            val order =
                PackLoader
                    .load(shuffled)
                    .feeds
                    .getValue("mini-extract")
                    .processors
                    .map { it.family }
            order.first() shouldBe "split"
            // compile is first in the feed, so it runs as soon as its last input (link-mentions) is ordered
            order[order.indexOf("link-mentions") + 1] shouldBe "compile"
            (order.indexOf("records-review") > order.indexOf("consolidate-review")) shouldBe true
        }

        "queues: work_<family> and _hi for every worker-hosted family, none for docwh-pipeline's own kinds" {
            rag.queues() shouldContainExactly
                listOf(
                    "work_chunk_recursive",
                    "work_chunk_recursive_hi",
                    "work_chunk_sentence",
                    "work_chunk_sentence_hi",
                    "work_lemmatize",
                    "work_lemmatize_hi",
                    "work_classify_sheet",
                    "work_classify_sheet_hi",
                    "work_sheet_mentions",
                    "work_sheet_mentions_hi",
                    "work_link_sheet",
                    "work_link_sheet_hi",
                    "work_sheet_item",
                    "work_sheet_item_hi",
                )
        }

        "graph/cycle — the cycle's path is named" {
            val root =
                TestPack.copy().edit("processors/classify-sections.yaml") {
                    it.replace("consumes: [Section, \"Import.review\"]", "consumes: [Section, \"Mention[item]\"]")
                }
            TestPack.refused(root, "graph/cycle").detail shouldContain
                "classify-sections → cz-mentions → link-mentions → classify-sections"
        }

        "graph/two-primaries — two primary producers of one type in one feed" {
            val root =
                TestPack.copy().edit("processors/llm-mentions.yaml") { it.replace("role: mentor", "role: primary") }
            TestPack.refused(root, "graph/two-primaries").detail shouldContain "cz-mentions and llm-mentions"
        }

        "Mention[item] and Mention[person] are two types; a bare Mention overlaps both" {
            val person =
                TestPack.copy().edit("processors/llm-mentions.yaml") {
                    it
                        .replace(
                            "role: mentor",
                            "role: primary",
                        ).replace("produces: [\"Mention[item]\"]", "produces: [\"Mention[person]\"]")
                }
            PackLoader
                .load(person)
                .feeds
                .getValue("mini-extract")
                .processors.size shouldBe 15
            val bare =
                TestPack.copy().edit("processors/llm-mentions.yaml") {
                    it
                        .replace(
                            "role: mentor",
                            "role: primary",
                        ).replace("produces: [\"Mention[item]\"]", "produces: [Mention]")
                }
            TestPack.refused(bare, "graph/two-primaries")
        }

        "graph/two-refiners — two families refining one type have no order" {
            val root =
                TestPack.copy().cloneFamily("link-mentions", "link-mentions-b").edit("pack.yaml") {
                    it.replace("    - link-mentions\n", "    - link-mentions\n    - link-mentions-b\n")
                }
            TestPack.refused(root, "graph/two-refiners")
        }

        "graph/ambiguous-producer — an unselected Chunk consume with two producers" {
            val root =
                TestPack.copy().edit("processors/embed-chunks.yaml") {
                    it.replace("consumes: [\"Chunk[chunk-recursive]\"]", "consumes: [Chunk]")
                }
            TestPack.refused(root, "graph/ambiguous-producer", "processors/embed-chunks.yaml")
        }

        "graph/no-producer — a consumed type nothing produces, or a selector naming a non-producer" {
            val typo =
                TestPack.copy().edit("processors/embed-chunks.yaml") {
                    it.replace("Chunk[chunk-recursive]", "Chunk[chunk-sentense]")
                }
            TestPack.refused(typo, "graph/no-producer").detail shouldContain "'chunk-sentense' does not produce Chunk"
            TestPack.refused(
                TestPack.copy().edit("pack.yaml") { it.replace("mini-rag: [split, ", "mini-rag: [") },
                "graph/no-producer",
            )
        }

        "graph/queue-name — a family whose queue name pgmq cannot hold" {
            val long = "lemmatize-" + "x".repeat(32)
            val root =
                TestPack.copy().cloneFamily("lemmatize", long).edit("pack.yaml") {
                    it.replace("lemmatize, embed-chunks,", "lemmatize, embed-chunks, $long,")
                }
            TestPack.refused(root, "graph/queue-name", "processors/$long.yaml")
        }

        "graph/unknown-family — a mirror_of outside the feed" {
            TestPack.refused(
                TestPack.copy().edit("processors/cz-mentions.yaml") {
                    it.replace("mirror_of: llm-mentions", "mirror_of: gpt-mentions")
                },
                "graph/unknown-family",
            )
        }

        // ── Hosted queue and processing graph regressions ───────────────────────────────────────────────────────────────────────────────────────────

        "a hosted family's queue is checked too — a 40-character split family is graph/queue-name" {
            val long = "split-" + "x".repeat(34)
            val root =
                TestPack.copy().cloneFamily("embed-chunks", long).edit("pack.yaml") {
                    it.replace("lemmatize, embed-chunks,", "lemmatize, embed-chunks, $long,")
                }
            TestPack.refused(root, "graph/queue-name", "processors/$long.yaml")
        }

        "a when: type resolves as consumes does — its producer selector honoured, an unproduced one refused" {
            val root =
                TestPack
                    .copy()
                    .cloneFamily("chunk-sentence", "chunker")
                    .edit("pack.yaml") {
                        it
                            .replace("lemmatize, embed-chunks,", "lemmatize, embed-chunks, chunker,")
                            .replace("    - embed-chunks\n", "    - embed-chunks\n    - chunker\n")
                    }.edit("processors/lemmatize.yaml") { it.replace("when: \"\"", "when: \"exists(Chunk[chunker])\"") }
            val rag = PackLoader.load(root).feeds.getValue("mini-rag")
            rag.whenSourcesOf("lemmatize") shouldBe mapOf("Chunk[chunker]" to listOf("chunker"))
            val unproduced =
                TestPack.copy().edit("processors/lemmatize.yaml") {
                    it.replace("when: \"\"", "when: \"exists(Statement[review])\"")
                }
            TestPack.refused(unproduced, "graph/no-producer", "processors/lemmatize.yaml").message!! shouldContain
                "lemmatize's when: reads Statement[review]"
        }

        "a refiner hides only the producers it refines — a bare Mention reads link-mentions and person-mentions" {
            val root =
                TestPack
                    .copy()
                    .cloneFamily("cz-mentions", "person-mentions")
                    .edit("processors/person-mentions.yaml") {
                        it
                            .replace("produces: [\"Mention[item]\"]", "produces: [\"Mention[person]\"]")
                            .replace("mirror_of: llm-mentions\n", "")
                    }.edit(
                        "pack.yaml",
                    ) { it.replace("    - cz-mentions\n", "    - cz-mentions\n    - person-mentions\n") }
                    .edit("processors/compile.yaml") {
                        it.replace("consumes: [Section, \"Mention[item]\"]", "consumes: [Section, Mention]")
                    }
            val graph = PackLoader.load(root).feeds.getValue("mini-extract")
            graph.sourcesOf("compile").getValue("Mention").toSet() shouldBe setOf("link-mentions", "person-mentions")
            // A consumer of Mention[item] reads it from the refiner only
            graph.sourcesOf("normalize-review").getValue("Mention[item]") shouldBe listOf("link-mentions")
        }

        "a refiner that also reads another type a producer emits hides only the type it refines" {
            val root =
                TestPack
                    .copy()
                    .cloneFamily("cz-mentions", "person-mentions")
                    .edit("processors/person-mentions.yaml") {
                        it
                            .replace("produces: [\"Mention[item]\"]", "produces: [\"Mention[person]\", Decision]")
                            .replace("mirror_of: llm-mentions\n", "")
                    }.edit(
                        "pack.yaml",
                    ) { it.replace("    - cz-mentions\n", "    - cz-mentions\n    - person-mentions\n") }
                    .edit("processors/compile.yaml") {
                        it.replace("consumes: [Section, \"Mention[item]\"]", "consumes: [Section, Mention]")
                    }.edit("processors/link-mentions.yaml") {
                        // link-mentions reads person-mentions' Decision too — not its Mention[person]
                        it.replace("consumes: [\"Mention[item]\"]", "consumes: [\"Mention[item]\", Decision]")
                    }
            val graph = PackLoader.load(root).feeds.getValue("mini-extract")
            graph.sourcesOf("compile").getValue("Mention").toSet() shouldBe setOf("link-mentions", "person-mentions")
            graph.sourcesOf("normalize-review").getValue("Mention[item]") shouldBe listOf("link-mentions")
        }
    })
