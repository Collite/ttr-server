// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import org.tatrman.dx.protocol.PackYaml

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlin.io.path.readText

/**
 * The engine registry docwh-pipeline reads is canonical `fixtures/dx/types/engine.yaml` (through
 * dx-protocol, no copy here), valid against the shared `type-registry.schema.json`; the schemas docwh-pipeline
 * validates a pack with are the fixture files themselves.
 */
class EngineRegistrySpec :
    StringSpec({
        "engine.yaml is a valid type registry" {
            val engine = PackYaml.read(TestPack.registryFixtures.resolve("types/engine.yaml").readText())
            PackSchemas.violations(PackSchemas.typeRegistry, engine).shouldBeEmpty()
        }

        "the schemas on the classpath are the shared fixture files, byte for byte" {
            for (name in listOf("processor-manifest", "type-registry", "rules")) {
                PackSchemas.text(name) shouldBe
                    TestPack.registryFixtures.resolve("schemas/$name.schema.json").readText()
            }
        }

        "the structural set carries the engine's unit levels" {
            val r = TestPack.pack.registry
            r.type("Chunk")!!.unitLevel shouldBe "section"
            r.type("Mention")!!.unitLevel shouldBe "chunk"
            r.type("SectionKind")!!.unitLevel shouldBe "section"
            listOf("Verdict", "Decision", "Match").map { r.type(it)!!.unitLevel }.distinct() shouldBe listOf("section")
        }
    })
