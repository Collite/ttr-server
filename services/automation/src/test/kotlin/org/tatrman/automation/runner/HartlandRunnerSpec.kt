// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.automation.bundle.*
import org.tatrman.automation.staging.*
import java.nio.file.Files
import java.nio.file.Path

private val FIXTURE = Path.of("src/test/resources/runner/hartland")

internal fun realRecipe(name: String): LoadedRecipe {
    val dir = FIXTURE.resolve("$name.bundle")
    val m = RecipeManifest.parse(Files.readString(dir.resolve("manifest.json")))
    val statements =
        Files.walk(dir).use { paths ->
            paths
                .filter { it.toString().endsWith(".sql") }
                .toList()
                .associate { dir.relativize(it).toString() to Files.readString(it) }
        }
    return LoadedRecipe(name, m, requireNotNull(m.recipe), statements)
}

class HartlandRunnerSpec :
    StringSpec({
        "all six real au.2 bundles decode with every executable file hash checked" {
            for (name in listOf(
                "release_order",
                "decide_return",
                "monitor_inbound",
                "settle",
                "reorder_proposals",
                "winback",
            )) {
                val r = realRecipe(name)
                r.manifest.toolchain shouldBe "org.tatrman:ttrp:0.17.3-au.2"
                for (island in r.manifest.islands) {
                    for (o in island.outputs) {
                        Fingerprints.sha256(r.statements.getValue(o.file)) shouldBe o.sha256
                        o.combine?.let { c -> Fingerprints.sha256(r.statements.getValue(c.file)) shouldBe c.sha256 }
                    }
                }
                for (part in r.recipe.parts) Fingerprints.sha256(r.statements.getValue(part.file)) shouldBe part.sha256
            }
        }
    })
