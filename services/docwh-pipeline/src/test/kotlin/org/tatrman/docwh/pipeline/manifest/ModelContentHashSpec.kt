// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.manifest

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.io.path.appendText
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The mirror of ttr-core's `ModelContentHash.of`. The cross-implementation check: the PX
 * pack's `index.json` was written by ttr-concept, and this hash must equal it.
 */
class ModelContentHashSpec :
    StringSpec({
        val pinned =
            Json
                .parseToJsonElement(TestPack.dir.resolve("types/generated/index.json").readText())
                .jsonObject
                .getValue("snapshotHash")
                .jsonPrimitive.content

        "it equals the snapshotHash ttr-concept wrote for the PX model" {
            ModelContentHash.of(TestPack.dir.resolve("model")) shouldBe pinned
        }

        "it depends on the bytes only: another path and a touch hash the same" {
            val model = TestPack.copy().resolve("model")
            Files.list(model).use { s -> s.forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(0)) } }
            ModelContentHash.of(model) shouldBe pinned
        }

        "one changed byte changes it; a layout file does not" {
            val model = TestPack.copy().resolve("model")
            model.resolve("layout.ttrl").writeText("layout x {}\n")
            ModelContentHash.of(model) shouldBe pinned
            model.resolve("cn.ttrm").appendText(" ")
            ModelContentHash.of(model) shouldNotBe pinned
        }

        // ── docproc's rules (model_hash.py) ─────────────────────────────────────────────────────

        "a symlinked model file is refused (registry/model-outside-pack), as docproc refuses it" {
            val pack = TestPack.copy()
            val outside = Files.createTempFile("outside-", ".ttr").also { it.writeText("model x {}\n") }
            Files.createSymbolicLink(pack.resolve("model/x.ttr"), outside)
            shouldThrow<PackRefusedException> { ModelContentHash.of(pack.resolve("model")) }.slug shouldBe
                "registry/model-outside-pack"
        }

        "a file named exactly .ttr is model, as ttr-core hashes it and ttr-metadata loads it (ttr-core#343)" {
            val model = TestPack.copy().resolve("model")
            model.resolve(".ttr").writeText("model hidden {}\n")
            ModelContentHash.of(model) shouldNotBe pinned
        }
    })
