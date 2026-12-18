// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import org.tatrman.dx.protocol.EngineTypes
import kotlin.io.path.readText
import org.tatrman.docwh.pipeline.manifest.TestPack.edit
import org.tatrman.docwh.pipeline.manifest.TestPack.write

/**
 * The merged registry: the engine set ∪ the pack's model types, whose schemas come only
 * from `types/generated/` and are held to `index.json`.
 */
class TypeRegistrySpec :
    StringSpec({
        val registry = TestPack.pack.registry

        "engine ∪ pack: the thirteen structural types and the four model types" {
            registry.types.keys shouldContainExactlyInAnyOrder
                EngineTypes.load().map { it.key } +
                listOf("Statement[review]", "Record.review", "Statement[claim]", "Record.claim")
            registry.packTypes.map { it.key } shouldContainExactlyInAnyOrder
                listOf("Statement[review]", "Record.review", "Statement[claim]", "Record.claim")
            registry.type("Record.review")!!.feedsRecords shouldBe true
            registry.type("Statement[review]")!!.feedsRecords shouldBe false
            registry.type("Record.review")!!.unitLevel shouldBe "subject"
            registry.type("Mention")!!.tier shouldBe TypeTier.STRUCTURAL
        }

        "a model type's schema is its rendered file's text" {
            registry.type("Statement[review]")!!.schemaJson shouldBe
                TestPack.dir.resolve("types/generated/Statement.review.schema.json").readText()
        }

        "names resolve: a model key, Import.<name> to Import, a selector by kind or by producer" {
            registry.resolve("Statement[review]") shouldBe
                TypeRef("Statement[review]", "Statement[review]", "Statement[review]", null, false)
            registry.resolve("Import.review") shouldBe TypeRef("Import.review", "Import.review", "Import", null, true)
            registry.resolve("Mention[item]") shouldBe TypeRef("Mention[item]", "Mention", "Mention", "item", false)
            registry.resolve("Chunk[chunk-recursive]") shouldBe
                TypeRef("Chunk[chunk-recursive]", "Chunk", "Chunk", "chunk-recursive", true)
            registry.resolve("Statement[foo]") shouldBe null
            registry.resolve("Nope") shouldBe null
        }

        "a predicate name resolves to its longest type prefix" {
            registry.resolveField("Import.review.rating")!!.name shouldBe "Import.review"
            registry.resolveField("Mention[item].surface")!!.written shouldBe "Mention[item]"
            registry.resolveField("SectionKind.kind")!!.key shouldBe "SectionKind"
            registry.resolveField("SectionKind")!!.key shouldBe "SectionKind"
            registry.resolveField("Statement[review].sentiment")!!.key shouldBe "Statement[review]"
            registry.resolveField("Nope.kind") shouldBe null
        }

        "the version names the content: stable for the same pack, another when a schema changes" {
            registry.version shouldMatch Regex("hartland-mini\\.v1\\.[0-9a-f]{12}")
            PackLoader.load(TestPack.copy()).registry.version shouldBe registry.version
            // a structural pack type with its own schema changes the content without touching the model
            val changed =
                TestPack
                    .copy()
                    .write(
                        "types/schemas/ImportReview.schema.json",
                        """{"${'$'}schema":"$SCHEMA_2020","type":"object"}""",
                    ).edit("types/registry.yaml") {
                        "$it  - key: Import.review\n    tier: structural\n    unit_level: section\n" +
                            "    schema: schemas/ImportReview.schema.json\n"
                    }
            val other = PackLoader.load(changed).registry
            other.version shouldNotBe registry.version
            other.packTypes.map { it.key } shouldContainAll listOf("Import.review")
            other.resolve("Import.review")!!.key shouldBe "Import.review"
        }

        "registry/snapshot-mismatch — the model changed since render-types" {
            val root = TestPack.with("model/cn.ttrm") { "$it\n" }
            TestPack.refused(root, "registry/snapshot-mismatch", "types/generated/index.json")
        }

        "registry/file-hash — a generated file edited by hand" {
            val root =
                TestPack.with(
                    "types/generated/Record.review.schema.json",
                ) { it.replace("\"title\"", "\"title\" ") }
            TestPack.refused(root, "registry/file-hash", "types/generated/Record.review.schema.json")
        }

        "registry/unlisted-file — a schema under generated/ the index does not list" {
            val root = TestPack.withFile("types/generated/Extra.schema.json", "{}\n")
            TestPack.refused(root, "registry/unlisted-file", "types/generated/Extra.schema.json")
        }

        "registry/feeds-records-structural — only a model type feeds records" {
            val root =
                TestPack.with("types/registry.yaml") {
                    "$it  - key: Import.review\n    tier: structural\n    unit_level: section\n" +
                        "    feeds_records: true\n    schema: schemas/X.schema.json\n"
                }
            TestPack.refused(root, "registry/feeds-records-structural", "types/registry.yaml").detail shouldBe
                "Import.review is structural: only a model type feeds records"
        }

        "registry/index-mismatch — a declared model type the index lacks, or one that disagrees with it" {
            TestPack.refused(
                TestPack.with("types/registry.yaml") {
                    "$it  - key: \"Statement[item]\"\n    tier: model\n    unit_level: section\n" +
                        "    feeds_records: false\n    rendered_from: { entity: er.entity.item, kind: statement }\n"
                },
                "registry/index-mismatch",
                "types/registry.yaml",
            )
            TestPack.refused(
                TestPack.with("types/registry.yaml") { it.replaceFirst("unit_level: section", "unit_level: document") },
                "registry/index-mismatch",
            )
        }

        "registry/engine-key — a pack never redeclares an engine type" {
            val root =
                TestPack.with("types/registry.yaml") {
                    "$it  - key: Mention\n    tier: structural\n    unit_level: chunk\n    schema: schemas/Mention.schema.json\n"
                }
            TestPack.refused(root, "registry/engine-key", "types/registry.yaml")
        }

        "registry/schema — a structural type's schema that is a symlink out of types/" {
            val entry =
                "  - key: Import.extra\n    tier: structural\n    unit_level: section\n" +
                    "    schema: schemas/Extra.schema.json\n"
            val schema = """{"${'$'}schema": "$SCHEMA_2020", "type": "object"}"""
            val plain = TestPack.with("types/registry.yaml") { "$it$entry" }
            java.nio.file.Files
                .createDirectories(plain.resolve("types/schemas"))
            java.nio.file.Files
                .writeString(plain.resolve("types/schemas/Extra.schema.json"), schema)
            PackLoader.load(plain).registry.type("Import.extra") shouldNotBe null
            val linked = TestPack.with("types/registry.yaml") { "$it$entry" }
            val outside =
                java.nio.file.Files
                    .createTempFile("extra-", ".schema.json")
            java.nio.file.Files
                .writeString(outside, schema)
            java.nio.file.Files
                .createDirectories(linked.resolve("types/schemas"))
            java.nio.file.Files
                .createSymbolicLink(linked.resolve("types/schemas/Extra.schema.json"), outside)
            TestPack.refused(linked, "registry/schema", "types/registry.yaml")
        }

        "registry/schema — registry.yaml against the shared type-registry.schema.json" {
            TestPack.refused(
                TestPack.with("types/registry.yaml") { it.replace("tier: model", "tier: modle") },
                "registry/schema",
            )
        }

        "a boolean schema (true) loads — it has no kind property, so it is producer-bound" {
            val entry =
                "  - key: Import.anything\n    tier: structural\n    unit_level: section\n" +
                    "    schema: schemas/Anything.schema.json\n"
            val root = TestPack.with("types/registry.yaml") { "$it$entry" }
            java.nio.file.Files
                .createDirectories(root.resolve("types/schemas"))
            java.nio.file.Files
                .writeString(root.resolve("types/schemas/Anything.schema.json"), "true")
            val registry = PackLoader.load(root).registry
            registry.type("Import.anything") shouldNotBe null
            registry.resolve("Import.anything[cz-mentions]")!!.byProducer shouldBe true
        }
    })

private const val SCHEMA_2020 = "https://json-schema.org/draft/2020-12/schema"
