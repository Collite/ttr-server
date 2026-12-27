// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.identity.AuthorMap
import org.tatrman.ttr.metadata.model.Model
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** `src/test/resources/workflow-bundles`: bundles of workflows, written by hand (README there). Specs copy them. */
object WorkflowBundles {
    private val fixtures: Path = Path.of("src/test/resources/workflow-bundles").toAbsolutePath()
    private const val PREFIX = "wf"
    const val RELEASE_ORDER = "${PREFIX}_release_order_0a1b2c3d4e5f"
    const val ROUTE_ORDER = "${PREFIX}_route_order_1a1b2c3d4e5f"
    const val RELEASE_ALL = "${PREFIX}_release_all_2a1b2c3d4e5f"
    const val SETTLE_ORDER = "${PREFIX}_settle_order_3a1b2c3d4e5f"
    const val FORMAT_ANSWER = "${PREFIX}_format_answer_111111111111"
    const val NEXT_FORMAT_ANSWER = "${PREFIX}_format_answer_222222222222"

    /** The bundles as a commit has them, laid over [target]. */
    fun copy(target: Path = Files.createTempDirectory("workflow-bundles")): Path {
        copyFixtureTree(fixtures.resolve("automation"), target.resolve("automation"))
        return target
    }

    /** What the compiler made of the sample workflows, as a commit has it (README there). */
    fun compiled(): Path =
        Files.createTempDirectory("compiled-bundles").also {
            copyFixtureTree(Path.of("src/test/resources/compiled-bundles").toAbsolutePath(), it)
        }

    fun manifest(name: String) = "automation/$name/$name.bundle/manifest.json"

    fun bpmn(name: String) = "automation/$name/$name.bundle/bpmn/$name.bpmn"

    /** The later version of `format_answer`; its caller names it, and the caller's own file and key stay. */
    fun Path.withNextAnswer() {
        val bundle = resolve("automation/format_answer/format_answer.bundle")
        bundle.toFile().deleteRecursively()
        copyFixtureTree(fixtures.resolve("next/format_answer.bundle"), bundle)
        edit(manifest("settle_order")) { it.replace(FORMAT_ANSWER, NEXT_FORMAT_ANSWER) }
    }

    /** Adds [keys] to the declaration at [at], as `request.properties.weight`, in the manifest of the workflow [name]. */
    fun Path.declare(
        name: String,
        at: String,
        keys: String,
    ) = edit(manifest(name)) { text ->
        fun JsonObject.with(path: List<String>): JsonObject {
            if (path.isEmpty()) return JsonObject(this + Json.parseToJsonElement(keys).jsonObject)
            val inner: JsonElement = getValue(path.first())
            return JsonObject(this + (path.first() to inner.jsonObject.with(path.drop(1))))
        }
        "${Json.parseToJsonElement(text).jsonObject.with(listOf("workflow") + at.split('.'))}"
    }

    /** Changes a workflow's file and names the changed file in its manifest. */
    fun Path.editBpmn(
        name: String,
        change: (String) -> String,
    ) {
        val before = Fingerprints.sha256(resolve(bpmn(name)).readText())
        edit(bpmn(name), change)
        edit(manifest(name)) { it.replace(before, Fingerprints.sha256(resolve(bpmn(name)).readText())) }
    }

    fun checkout(
        dir: Path,
        commit: String = "0123456789abcdef0123456789abcdef01234567",
        branch: String = "master",
    ) = Checkout(dir, branch, commit, "Process Owner", "owner@example.org")

    fun loader(longestStep: Duration = Duration.ofSeconds(120)) =
        object : BundleLoader(AuthorMap(emptyMap()), Clock.systemUTC(), longestStep) {
            override fun reconciled(
                automationRoot: Path,
                model: Model,
            ): Model = ProgramData.addTo(automationRoot, model)
        }

    fun load(
        dir: Path,
        longestStep: Duration = Duration.ofSeconds(120),
    ): Bundle = loader(longestStep).load(checkout(dir), BundleKind.SERVED)

    private fun Path.edit(
        file: String,
        change: (String) -> String,
    ) = resolve(file).let { it.writeText(change(it.readText())) }
}
