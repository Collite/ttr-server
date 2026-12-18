// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/**
 * Checks the structural registry entries, schema fixture bytes and schema ID prefixes
 * using the classpath resources and the `dx.fixtures` directory supplied by Gradle.
 * The check compares schema bytes and IDs. Metaschema and payload validation are separate.
 */
class EngineTypesSpec :
    StringSpec({
        val types = EngineTypes.load()
        val dir = File(requireNotNull(System.getProperty("dx.fixtures")), "types")

        "the engine set is the structural registry plus SectionKind and UnitDiff" {
            types.map { it.key } shouldContainExactly
                listOf(
                    "Section",
                    "SectionKind",
                    "Sentence",
                    "Chunk",
                    "Mention",
                    "Candidate",
                    "Modifier",
                    "Date",
                    "Verdict",
                    "Decision",
                    "Match",
                    "Import",
                    "UnitDiff",
                )
            types.all { it.tier == "structural" && !it.feedsRecords && it.version == "engine-1" } shouldBe true
            types.single { it.key == "Chunk" }.unitLevel shouldBe "section"
        }

        "each schema is the fixture file's text" {
            for (t in types) {
                t.schemaJson shouldBe File(dir, "schemas/${t.key}.schema.json").readText()
                Json
                    .parseToJsonElement(t.schemaJson)
                    .jsonObject
                    .getValue("\$id")
                    .jsonPrimitive.content shouldStartWith
                    "ttr:types/${t.key}"
            }
        }

        "Mention gains kind and member (the selector Mention[item] and link's member)" {
            val props =
                Json
                    .parseToJsonElement(types.single { it.key == "Mention" }.schemaJson)
                    .jsonObject
                    .getValue("properties")
                    .jsonObject
            (props.keys.containsAll(setOf("kind", "member", "surface", "candidates"))) shouldBe true
        }

        "Import.<name> resolves to Import unless the registry declares the exact key" {
            val declared = types.map { it.key }.toSet()
            EngineTypes.resolve("Import.review", declared) shouldBe "Import"
            EngineTypes.resolve("Import.review", declared + "Import.review") shouldBe "Import.review"
            EngineTypes.resolve("Mention", declared) shouldBe "Mention"
            EngineTypes.resolve("Import.Review", declared) shouldBe null
            EngineTypes.resolve("Statement[review]", declared) shouldBe null
        }
    })
