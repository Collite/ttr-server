// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.dx.protocol.PackYaml

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The processor version hash: what can change a processor's output changes it, a YAML reformat
 * does not, and a host image bump is a version of every family it hosts.
 */
class VersionHashSpec :
    StringSpec({
        fun hashes(
            root: Path,
            code: Map<String, String> = emptyMap(),
        ) = PackLoader.load(root, code).processors.mapValues { it.value.versionHash }

        val base = hashes(TestPack.dir)

        fun manifest(yaml: String) = ProcessorManifest.of("processors/x.yaml", PackYaml.read(yaml) as JsonObject, yaml)

        fun hashOf(
            root: Path,
            yaml: String,
            warnings: MutableList<PackWarning> = mutableListOf(),
        ) = VersionHash.of(manifest(yaml), root, emptyMap(), warnings)

        val llm =
            "family: x\nversion: 1\nkind: llm-extract\nhost: docproc-llm\n" +
                "graph: { unit: section, when: \"\", consumes: [Section], produces: [] }\n" +
                "engine: { prompt: prompts/x.md, schema: types/x.schema.json, model: { route: strong, pin: \"\" } }\n"

        "identical inputs give an identical hash, `sha256:`-prefixed" {
            hashes(TestPack.copy()) shouldBe base
            base.getValue("split") shouldStartWith "sha256:"
            base.values.toSet().size shouldBe base.size
        }

        "a cost limit is not a version: stating one opens no job" {
            val root =
                TestPack.with("processors/compile.yaml") {
                    it.replace("budget: {", "budget: { max_cost_per_run_usd: 0.05,")
                }
            PackLoader
                .load(root)
                .processors
                .getValue("compile")
                .manifest.budget
                ?.maxCostPerRunUsd shouldBe 0.05
            hashes(root) shouldBe base
        }

        "a whitespace or style reformat of the YAML is not a version" {
            val root =
                TestPack.with("processors/chunk-recursive.yaml") {
                    require("params: { max_tokens: 200" in it)
                    it.replace(
                        "  params: { max_tokens: 200, overlap: 0, separators: [\"\\n\\n\", \"\\n\", \". \", \" \"], tokenizer: cl100k_base }",
                        "  params:\n    tokenizer:    cl100k_base\n    overlap: 0\n    max_tokens: 200\n    separators:\n      - \"\\n\\n\"\n      - \"\\n\"\n      - \". \"\n      - \" \"",
                    ) + "\n# a comment\n"
                }
            hashes(root).getValue("chunk-recursive") shouldBe base.getValue("chunk-recursive")
        }

        "a changed engine parameter, model.pin or graph is a version" {
            hashes(
                TestPack.with("processors/chunk-recursive.yaml") { it.replace("max_tokens: 200", "max_tokens: 201") },
            ).getValue("chunk-recursive") shouldNotBe base.getValue("chunk-recursive")
            hashes(TestPack.with("processors/review-extract.yaml") { it.replace("pin: \"\"", "pin: \"2026-10\"") })
                .getValue("review-extract") shouldNotBe base.getValue("review-extract")
            hashes(
                TestPack.with(
                    "processors/link-mentions.yaml",
                ) { it.replace("exists(Mention[item])", "exists(Mention)") },
            ).getValue("link-mentions") shouldNotBe base.getValue("link-mentions")
        }

        "the budget, measurement and description are not a version" {
            val root =
                TestPack.with("processors/link-mentions.yaml") {
                    it
                        .replace(
                            "timeout_s: 30",
                            "timeout_s: 45",
                        ).replace("min_f1_span: 0.9", "min_f1_span: 0.8")
                        .replace("Links an", "Links any")
                }
            hashes(root).getValue("link-mentions") shouldBe base.getValue("link-mentions")
        }

        "one byte in a rules file or a gazetteer is a version of the family that names it, and of no other" {
            val rules = hashes(TestPack.with("rules/normalize-review.v1.yaml") { "$it\n" })
            rules.getValue("normalize-review") shouldNotBe base.getValue("normalize-review")
            rules.filterKeys { it != "normalize-review" } shouldBe base.filterKeys { it != "normalize-review" }
            hashes(TestPack.with("gazetteers/items.tsv") { "$it\n" }).getValue("cz-mentions") shouldNotBe
                base.getValue("cz-mentions")
        }

        "one byte in the prompt, the schema or a pack: chunker module is a version" {
            val root = Files.createTempDirectory("vh-")
            root
                .resolve("prompts")
                .createDirectories()
                .resolve("x.md")
                .writeText("Extract.\n")
            root
                .resolve("types")
                .createDirectories()
                .resolve("x.schema.json")
                .writeText("{}\n")
            val first = hashOf(root, llm)
            root.resolve("prompts/x.md").appendText("!")
            val second = hashOf(root, llm)
            second shouldNotBe first
            root.resolve("types/x.schema.json").writeText("{ }\n")
            hashOf(root, llm) shouldNotBe second

            val chunker =
                "family: x\nversion: 1\nkind: chunk\nhost: docproc\n" +
                    "graph: { unit: section, when: \"\", consumes: [Section], produces: [Chunk] }\n" +
                    "engine: { strategy: \"pack:chunkers/mine.py#Mine\" }\n"
            root
                .resolve("chunkers")
                .createDirectories()
                .resolve("mine.py")
                .writeText("class Mine: pass\n")
            val c1 = hashOf(root, chunker)
            root.resolve("chunkers/mine.py").appendText("#")
            hashOf(root, chunker) shouldNotBe c1
        }

        "inline decoding numbers keep the hash they had before profiles; a profile's name is a version" {
            val root = Files.createTempDirectory("vh-")

            fun decoding(value: String) = hashOf(root, llm.replace("model: {", "decoding: $value, model: {"))
            val inline = decoding("{ temperature: 0, seed: 7, max_output_tokens: 800 }")
            inline shouldBe "sha256:87475369ae22e0f76c3ff4d3de9dd76d3f8c2d19c4500da2e4e36fd1b76f1081"
            val low = decoding("{ profile: reasoning-low }")
            low shouldNotBe inline
            decoding("{ profile: reasoning-long }") shouldNotBe low
        }

        "the few-shot golden set is hashed file by file" {
            hashes(TestPack.with("golden/mini-gold-v1/split.yaml") { "$it\n" }).getValue("review-extract") shouldNotBe
                base.getValue("review-extract")
        }

        "a host's code version is part of every family it hosts (an image bump is a version bump)" {
            val bumped = hashes(TestPack.dir, mapOf("docproc" to "0.11.1"))
            bumped.getValue("lemmatize") shouldNotBe base.getValue("lemmatize")
            bumped.getValue("split") shouldBe base.getValue("split")
            bumped.getValue("review-extract") shouldBe base.getValue("review-extract")
        }

        "a named file the pack lacks is a manifest/missing-file warning; one outside the pack is refused" {
            val root = Files.createTempDirectory("vh-")
            val warnings = mutableListOf<PackWarning>()
            val missing = hashOf(root, llm, warnings)
            warnings.map { it.message } shouldContainExactly
                listOf(
                    "the engine block names prompts/x.md, which the pack lacks",
                    "the engine block names types/x.schema.json, which the pack lacks",
                )
            root
                .resolve("prompts")
                .createDirectories()
                .resolve("x.md")
                .writeText("")
            hashOf(root, llm) shouldNotBe missing
            shouldThrow<PackRefusedException> {
                hashOf(
                    root,
                    llm.replace("prompts/x.md", "../outside.md"),
                )
            }.slug shouldBe
                "manifest/file-outside-pack"
            val link = root.resolve("prompts/link.md")
            Files.createSymbolicLink(link, Files.createTempFile("outside-", ".md"))
            shouldThrow<PackRefusedException> {
                hashOf(
                    root,
                    llm.replace("prompts/x.md", "prompts/link.md"),
                )
            }.slug shouldBe
                "manifest/file-outside-pack"
            root.resolve("prompts/x.md").readText() shouldBe ""
        }
    })
