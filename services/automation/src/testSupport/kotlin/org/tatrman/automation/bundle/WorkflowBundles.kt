// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    private const val DIGITS = 12
    private val PARAMETERS =
        mapOf(
            "release_payment_block" to ("invoice_tolerance" to "50.00"),
            "release_stock_block" to ("released_sample" to "0.05"),
        )
    const val RELEASE_ORDER = "${PREFIX}_release_order_077dfd58843c"
    const val ROUTE_ORDER = "${PREFIX}_route_order_05747e58b8a4"
    const val RELEASE_ALL = "${PREFIX}_release_all_07a2966cd141"
    const val SETTLE_ORDER = "${PREFIX}_settle_order_9dd2b129bed3"
    const val FORMAT_ANSWER = "${PREFIX}_format_answer_5545c93dfcc5"
    const val NEXT_FORMAT_ANSWER = "${PREFIX}_format_answer_4644ada4ec3d"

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

    /** The same of the compiler this repository pins; [compiled] is of an older one. */
    fun compiledNow(): Path =
        Files.createTempDirectory("compiled-bundles-current").also {
            copyFixtureTree(Path.of("src/test/resources/compiled-bundles-current").toAbsolutePath(), it)
        }

    fun manifest(name: String) = "automation/$name/$name.bundle/manifest.json"

    fun bpmn(name: String) = "automation/$name/$name.bundle/bpmn/$name.bpmn"

    /** The later version of `format_answer`; its caller names it, and the caller's own file and key stay. */
    fun Path.withNextAnswer() {
        val bundle = resolve("automation/format_answer/format_answer.bundle")

        fun text() =
            Json
                .parseToJsonElement(bundle.resolve("manifest.json").readText())
                .jsonObject
                .getValue("fingerprints")
                .jsonObject
                .getValue("text")
                .jsonPrimitive.content
        val before = text()
        bundle.toFile().deleteRecursively()
        copyFixtureTree(fixtures.resolve("next/format_answer.bundle"), bundle)
        val after = text()
        edit(manifest("settle_order")) { it.replace(FORMAT_ANSWER, NEXT_FORMAT_ANSWER).replace(before, after) }
    }

    /**
     * Adds [keys] to the declaration at [at], as `request.properties.weight` or `steps.0.out`, in the manifest of the
     * workflow [name].
     */
    fun Path.declare(
        name: String,
        at: String,
        keys: String,
    ) = edit(manifest(name)) { text ->
        fun JsonElement.with(path: List<String>): JsonElement {
            if (path.isEmpty()) return JsonObject(jsonObject + Json.parseToJsonElement(keys).jsonObject)
            val rest = path.drop(1)
            if (this is JsonArray) {
                return JsonArray(mapIndexed { i, one -> if (i == path.first().toInt()) one.with(rest) else one })
            }
            return JsonObject(jsonObject + (path.first() to jsonObject.getValue(path.first()).with(rest)))
        }
        "${Json.parseToJsonElement(text).jsonObject.with(listOf("workflow") + at.split('.'))}"
    }

    /**
     * The compiled sample names three recipes and has none of them. Here they are, by hand, with nothing to decide, and
     * with the route that the review of the sample names. One uses a rule set and a shared context, which the workflow's
     * own `uses` does not name. Two have a parameter of the model, so that the values of no two are alike.
     */
    fun Path.recipes(change: (String) -> String = { it }) {
        val workflow = resolve(manifest("release_blocked_order")).readText()

        fun used(name: String) =
            Regex("\"name\": \"$name\",\\s*\"fingerprint\": \"([^\"]+)\"").find(workflow)!!.groupValues[1]
        for (name in listOf("release_comment_block", "release_payment_block", "release_stock_block")) {
            val operation = used("read_order_block")
            val (parameter, value) = PARAMETERS[name] ?: (null to null)
            val parameters = parameter?.let { """{"name": "$it", "type": "decimal", "value": "$value"}""" }.orEmpty()
            val values =
                Fingerprints.sha256("ttrp-recipe-values/1\n" + parameter?.let { "$it\tdecimal\t$value\n" }.orEmpty())
            val uses =
                if (name != "release_payment_block") {
                    ""
                } else {
                    """{"kind": "rule_set", "name": "who_may_release", "fingerprint": "sha256:r1"},
                       {"kind": "context", "name": "payment_history", "fingerprint": "sha256:c1"},
                       {"kind": "operation", "name": "read_order_block", "fingerprint": "$operation"}"""
                }
            val file = resolve(manifest(name))
            file.parent.toFile().mkdirs()
            file.writeText(
                change(
                    """{"schemaVersion": 5, "kind": "recipe", "name": "$name", "files": [], "tests": ["one"],
                        "uses": [$uses], "islands": [],
                        "recipe": {"roles": {"routes": [{"name": "released"}]}, "decision": {},
                        "parameters": [$parameters]},
                        "fingerprints": {"text": "${used(name)}", "values": "$values", "labels": ""}}""",
                ),
            )
        }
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

    /** [key] with the digits that belong to [file], a file that names it. */
    fun keyOf(
        key: String,
        file: String,
    ): String {
        val bare = key.dropLast(DIGITS)
        return bare + Fingerprints.sha256(file.replace(key, bare + "0".repeat(DIGITS))).substringAfter(':').take(DIGITS)
    }

    /** Changes a workflow's file as [editBpmn] does, and gives it the key of what it now is, for its callers too. */
    fun Path.rewrite(
        name: String,
        change: (String) -> String,
    ) {
        val key =
            Regex(
                "\"processKey\": *\"(wf_${name}_[0-9a-f]{12})\"",
            ).find(resolve(manifest(name)).readText())!!.groupValues[1]
        val changed = change(resolve(bpmn(name)).readText())
        val next = keyOf(key, changed)
        editBpmn(name) { changed.replace(key, next) }
        for (file in toFile().walk().filter { it.name == "manifest.json" }) {
            file.writeText(file.readText().replace(key, next))
        }
    }

    fun checkout(
        dir: Path,
        commit: String = "0123456789abcdef0123456789abcdef01234567",
        branch: String = "master",
    ) = Checkout(dir, branch, commit, "Process Owner", "owner@example.org")

    /**
     * [held] are the places that keep process files. Without [compared] a commit is read as one that was taken in
     * before: its manifests are not held against its model and against each other.
     */
    fun loader(
        longestStep: Duration = Duration.ofSeconds(120),
        held: List<HeldFiles> = emptyList(),
        compared: Boolean = true,
        callbackCredentials: Set<String> = setOf("TTR_CONN_PROCESS_ENGINE"),
    ) = object : BundleLoader(AuthorMap(emptyMap()), Clock.systemUTC(), longestStep, held, callbackCredentials) {
        override fun load(
            checkout: Checkout,
            kind: BundleKind,
            stored: Boolean,
        ): Bundle = super.load(checkout, kind, stored || !compared)

        override fun reconciled(
            automationRoot: Path,
            model: Model,
        ): Model = ProgramData.addTo(automationRoot, model)
    }

    fun load(
        dir: Path,
        longestStep: Duration = Duration.ofSeconds(120),
        compared: Boolean = true,
    ): Bundle = loader(longestStep, compared = compared).load(checkout(dir), BundleKind.SERVED)

    private fun Path.edit(
        file: String,
        change: (String) -> String,
    ) = resolve(file).let { it.writeText(change(it.readText())) }
}
