// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.nio.file.Files
import io.kotest.matchers.string.shouldContain
import kotlin.io.path.readText
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.dx.protocol.PackYaml

/**
 * The PX pack loads; each manifest rule refuses with its slug and names the file.
 */
class ManifestLoaderSpec :
    StringSpec({
        "the PX pack loads: nineteen manifests, both feeds" {
            val pack = TestPack.pack
            pack.name shouldBe "hartland-mini"
            pack.version shouldBe "1"
            pack.processors.keys shouldContainExactlyInAnyOrder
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
                    "classify-sheet",
                    "sheet-mentions",
                    "link-sheet",
                    "sheet-item",
                )
            pack.feeds.keys.toList() shouldContainExactly listOf("mini-rag", "mini-extract")
            pack.feeds
                .getValue("mini-rag")
                .processors
                .map { it.family } shouldContainExactly
                listOf(
                    "split",
                    "chunk-recursive",
                    "chunk-sentence",
                    "lemmatize",
                    "embed-chunks",
                    "classify-sheet",
                    "sheet-mentions",
                    "link-sheet",
                    "sheet-item",
                )
        }

        "a manifest keeps its file text (Processor.manifest_yaml) and its parsed fields" {
            val split =
                TestPack.pack.processors
                    .getValue("split")
                    .manifest
            split.yaml shouldBe TestPack.dir.resolve("processors/split.yaml").readText()
            split.host shouldBe "pipeline"
            split.budget shouldBe Budget(30, 2, null, null)
            TestPack.pack.processors
                .getValue("llm-mentions")
                .manifest.role shouldBe "mentor"
            TestPack.pack.processors
                .getValue("cz-mentions")
                .manifest.mirrorOf shouldBe "llm-mentions"
        }

        "the pack's prompts load without warnings and their bytes affect each family version hash" {
            TestPack.pack.warnings shouldBe emptyList()
            for ((family, prompt) in mapOf(
                "llm-mentions" to "prompts/llm-mentions.v1.md.j2",
                "review-extract" to "prompts/llm-extract.review.v1.md.j2",
            )) {
                Files.isRegularFile(TestPack.dir.resolve(prompt)) shouldBe true
                val copy = TestPack.with(prompt) { "$it\nTest-only hash probe.\n" }
                try {
                    PackLoader
                        .load(copy)
                        .processors
                        .getValue(family)
                        .versionHash shouldNotBe
                        TestPack.pack.processors
                            .getValue(family)
                            .versionHash
                } finally {
                    copy.toFile().deleteRecursively()
                }
            }
        }

        "manifest/schema — a schema violation, with its JSON pointer" {
            val e =
                TestPack.refused(
                    TestPack.with("processors/split.yaml") {
                        "$it\nfoo: 1\n"
                    },
                    "manifest/schema",
                    "processors/split.yaml",
                )
            e.detail shouldContain "foo"
            TestPack
                .refused(
                    TestPack.with("processors/split.yaml") { it.replace("timeout_s: 30", "timeout_s: 0") },
                    "manifest/schema",
                ).detail shouldContain "/budget/timeout_s"
        }

        "mentor sampling accepts legacy manifests and the full inclusive rate range" {
            val manifest = TestPack.dir.resolve("processors/llm-mentions.yaml").readText()
            manifestViolations(manifest) shouldBe emptyList()
            for (sample in listOf(
                "{rate: 0, floor: [novel, low_confidence]}",
                "{rate: 0.5, floor: [low_confidence, novel]}",
                "{rate: 1, floor: [novel, low_confidence]}",
            )) {
                withClue(sample) { manifestViolations(withSampling(manifest, sample)) shouldBe emptyList() }
            }
        }

        "sampling requires an explicit mentor or auditor role" {
            val manifest = TestPack.dir.resolve("processors/llm-mentions.yaml").readText()
            val sampled = withSampling(manifest, "{rate: 0.5, floor: [novel, low_confidence]}")
            manifestViolations(sampled) shouldBe emptyList()
            manifestViolations(sampled.replace("role: mentor", "role: auditor")) shouldBe emptyList()
            for (role in listOf("primary", "residual", "retired")) {
                withClue(role) {
                    val invalid = sampled.replace("role: mentor", "role: $role")
                    manifestViolations(invalid).single().pointer shouldBe "/role"
                }
            }
            manifestViolations(sampled.replace("role: mentor\n", "")).single().message shouldContain "role"
            manifestViolations(manifest.replace("role: mentor", "role: primary")) shouldBe emptyList()
        }

        "sampling rate needs a decimal point in scientific notation" {
            val manifest = TestPack.dir.resolve("processors/llm-mentions.yaml").readText()
            for (rate in listOf("0.05", "5.0e-2")) {
                withClue(rate) {
                    val sample = "{rate: $rate, floor: [novel, low_confidence]}"
                    manifestViolations(withSampling(manifest, sample)) shouldBe emptyList()
                }
            }
            val sample = "{rate: 5e-2, floor: [novel, low_confidence]}"
            manifestViolations(withSampling(manifest, sample)).single().pointer shouldBe "/engine/sample/rate"
        }

        "mentor sampling requires a closed block with a numeric rate and both unique floors" {
            val manifest = TestPack.dir.resolve("processors/llm-mentions.yaml").readText()
            for (sample in listOf(
                "0.5",
                "{rate: -0.1, floor: [novel, low_confidence]}",
                "{rate: 1.1, floor: [novel, low_confidence]}",
                "{rate: '0.5', floor: [novel, low_confidence]}",
                "{floor: [novel, low_confidence]}",
                "{rate: 0.5}",
                "{rate: 0.5, floor: novel}",
                "{rate: 0.5, floor: [novel]}",
                "{rate: 0.5, floor: [novel, other]}",
                "{rate: 0.5, floor: [novel, novel]}",
                "{rate: 0.5, floor: [novel, low_confidence, other]}",
                "{rate: 0.5, floor: [novel, low_confidence], extra: true}",
            )) {
                withClue(sample) { manifestViolations(withSampling(manifest, sample)).isNotEmpty() shouldBe true }
            }
        }

        "an llm-extract manifest names a decoding profile, or carries its own numbers, not both" {
            val manifest = TestPack.dir.resolve("processors/llm-mentions.yaml").readText()
            for (decoding in listOf(
                "{ profile: reasoning-low }",
                "{ profile: standard }",
                "{ temperature: 0, seed: 7, max_output_tokens: 800 }",
                "{ max_output_tokens: 800 }",
                "{}",
            )) {
                withClue(decoding) { manifestViolations(withDecoding(manifest, decoding)) shouldBe emptyList() }
            }
            for (decoding in listOf(
                "{ profile: reasoning-low, max_output_tokens: 800 }",
                "{ profile: reasoning-low, seed: 7 }",
                "{ profile: reasoning-low, temperature: 0 }",
                "{ profile: '' }",
                "{ profile: Reasoning Low }",
                "{ profile: 3 }",
                "{ profile: null }",
                "{ reasoning_effort: low, max_output_tokens: 800 }",
            )) {
                withClue(decoding) {
                    manifestViolations(withDecoding(manifest, decoding)).map {
                        it.pointer.substringBefore("/profile")
                    } shouldBe listOf("/engine/decoding")
                }
            }
        }

        "a pack whose family names a decoding profile loads: the name is not checked here" {
            val root =
                TestPack.with("processors/llm-mentions.yaml") {
                    withDecoding(it, "{ profile: known-to-the-extractor-only }")
                }
            try {
                PackLoader.load(root).processors.keys shouldBe TestPack.pack.processors.keys
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        for (kind in listOf(
            "llm-classify",
            "decide",
            "rerank",
            "compile",
            "diff",
            "import",
            "lemmatize",
            "link-pick",
        )) {
            "the open $kind engine accepts legacy options and refuses sampling" {
                val manifest =
                    TestPack.dir
                        .resolve("processors/llm-mentions.yaml")
                        .readText()
                        .replace("kind: llm-extract", "kind: $kind")
                        .replace("\nengine:\n", "\nengine:\n  legacy_option: true\n")
                val sample = "{rate: 0.5, floor: [novel, low_confidence]}"
                for (role in listOf("mentor", "auditor")) {
                    withClue(role) {
                        val legacy = manifest.replace("role: mentor", "role: $role")
                        manifestViolations(legacy) shouldBe emptyList()
                        manifestViolations(withSampling(legacy, sample)).map { it.pointer } shouldBe listOf("/kind")
                    }
                }
            }
        }

        "a different closed engine still rejects the sampling property" {
            val czMentions = TestPack.dir.resolve("processors/cz-mentions.yaml").readText()
            val manifest = czMentions.replace("role: primary", "role: auditor")
            manifestViolations(manifest) shouldBe emptyList()
            val sample = "{rate: 0.5, floor: [novel, low_confidence]}"
            manifestViolations(withSampling(manifest, sample)).any { "sample" in it.message } shouldBe true
        }

        "manifest/yaml — unreadable YAML (a duplicate key)" {
            TestPack.refused(
                TestPack.with("processors/split.yaml") {
                    "$it\nversion: 2\n"
                },
                "manifest/yaml",
                "processors/split.yaml",
            )
        }

        "manifest/unknown-kind" {
            TestPack.refused(
                TestPack.with("processors/lemmatize.yaml") {
                    it.replace("kind: lemmatize", "kind: lemmatise")
                },
                "manifest/unknown-kind",
                "processors/lemmatize.yaml",
            )
        }

        "manifest/unknown-host — a host outside the vocabulary, or none (docproc reads it)" {
            TestPack.refused(
                TestPack.with("processors/lemmatize.yaml") {
                    it.replace("host: docproc", "host: hermes")
                },
                "manifest/unknown-host",
            )
            TestPack
                .refused(
                    TestPack.with("processors/lemmatize.yaml") { it.replace("host: docproc\n", "") },
                    "manifest/unknown-host",
                ).detail shouldContain "runs on docproc"
        }

        "manifest/host-mismatch — a host the kind table contradicts" {
            TestPack.refused(
                TestPack.with("processors/lemmatize.yaml") {
                    it.replace("host: docproc", "host: pipeline")
                },
                "manifest/host-mismatch",
                "processors/lemmatize.yaml",
            )
            TestPack.refused(
                TestPack.with("processors/compile.yaml") {
                    it.replace("host: pipeline", "host: docproc")
                },
                "manifest/host-mismatch",
            )
        }

        "the paid chunkers run on docproc-llm: the schema requires it, the kind table agrees" {
            val semantic = { host: String ->
                TestPack.with("processors/chunk-sentence.yaml") {
                    it
                        .replace(
                            "host: docproc",
                            "host: $host",
                        ).replace("strategy: sentence-window", "strategy: semantic")
                }
            }
            PackLoader
                .load(semantic("docproc-llm"))
                .processors
                .getValue("chunk-sentence")
                .host shouldBe "docproc-llm"
            TestPack.refused(semantic("docproc"), "manifest/schema").detail shouldContain "/host"
        }

        "manifest/budget-required — a hosted manifest without timeout_s and retries" {
            TestPack.refused(
                TestPack.with("processors/lemmatize.yaml") {
                    it.replace("budget: { timeout_s: 30, retries: 2 }", "budget: { timeout_s: 30 }")
                },
                "manifest/budget-required",
            )
        }

        "manifest/compile-unit — compile runs per document: a compile at any other unit is refused, saying why" {
            for (unit in listOf("subject", "section")) {
                val e =
                    TestPack.refused(
                        TestPack.with("processors/compile.yaml") { it.replace("unit: document", "unit: $unit") },
                        "manifest/compile-unit",
                        "processors/compile.yaml",
                    )
                e.detail shouldContain "unit: document"
                e.detail shouldContain "nothing can retire them"
            }
        }

        "manifest/family-stem — family is the file's stem" {
            TestPack.refused(
                TestPack.with("processors/lemmatize.yaml") {
                    it.replace("family: lemmatize", "family: lemmas")
                },
                "manifest/family-stem",
            )
        }

        "manifest/unknown-type — a consumes/produces key the registry lacks; a producer selector in produces" {
            TestPack.refused(
                TestPack.with("processors/classify-sections.yaml") {
                    it.replace("consumes: [Section, \"Import.review\"]", "consumes: [Sectoin]")
                },
                "manifest/unknown-type",
                "processors/classify-sections.yaml",
            )
            TestPack.refused(
                TestPack.with("processors/chunk-recursive.yaml") {
                    it.replace("produces: [Chunk]", "produces: [\"Chunk[x]\"]")
                },
                "manifest/unknown-type",
            )
        }

        "manifest/retrieval-kind — a rerank in a feed; outside every feed it loads" {
            val rerank =
                "family: rerank-local\nversion: 1\nkind: rerank\n" +
                    "graph: { unit: chunk, when: \"\", consumes: [Chunk], produces: [] }\nengine: { model: local }\n"
            val loose = TestPack.withFile("processors/rerank-local.yaml", rerank)
            PackLoader.load(loose).processors.keys shouldContainExactlyInAnyOrder
                TestPack.pack.processors.keys + "rerank-local"
            val inFeed =
                loose.edit("pack.yaml") {
                    it.replace("lemmatize, embed-chunks,", "lemmatize, embed-chunks, rerank-local,")
                }
            TestPack.refused(inFeed, "manifest/retrieval-kind", "processors/rerank-local.yaml")
        }

        "when/parse — position and the expected token" {
            val e =
                TestPack.refused(
                    TestPack.with("processors/cz-mentions.yaml") {
                        it.replace("[review_body, claim_body]\"", "[review_body, claim_body\"")
                    },
                    "when/parse",
                    "processors/cz-mentions.yaml",
                )
            e.detail shouldContain "expected ]"
            e.detail shouldContain "predicate/syntax"
        }

        "when/unknown-type — a predicate over a type the registry lacks" {
            TestPack.refused(
                TestPack.with("processors/link-mentions.yaml") {
                    it.replace("exists(Mention[item])", "exists(Mentoin[item])")
                },
                "when/unknown-type",
                "processors/link-mentions.yaml",
            )
            TestPack.refused(
                TestPack.with("processors/normalize-review.yaml") {
                    it.replace("exists(Import.review)", "Statement[foo].x = 1")
                },
                "when/unknown-type",
            )
        }

        "pack/invalid and graph/unknown-family — the feed list itself" {
            TestPack.refused(
                TestPack.with("pack.yaml") {
                    it.replace("lemmatize, embed-chunks,", "lemmatize, lemmatize,")
                },
                "pack/invalid",
                "pack.yaml",
            )
            TestPack.refused(
                TestPack.with("pack.yaml") {
                    it.replace("lemmatize, embed-chunks,", "lemmatize, embed-pages,")
                },
                "graph/unknown-family",
            )
        }
    })

private fun manifestViolations(manifest: String): List<SchemaViolation> =
    PackSchemas.violations(PackSchemas.manifest, PackYaml.read(manifest))

private fun withSampling(
    manifest: String,
    sample: String,
): String {
    val engineLine = "\nengine:\n"
    require(manifest.split(engineLine).size == 2) { "fixture has no single engine: line" }
    return manifest.replace(engineLine, "$engineLine  sample: $sample\n")
}

private fun withDecoding(
    manifest: String,
    decoding: String,
): String {
    val line = Regex("(?m)^  decoding: .*$")
    require(line.findAll(manifest).count() == 1) { "fixture has no single decoding: line" }
    return manifest.replace(line, "  decoding: $decoding")
}
