// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.api

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.BundleFixture
import org.tatrman.automation.bundle.BundleSource
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.MemoryBook
import org.tatrman.automation.bundle.WorkflowBundles
import org.tatrman.automation.bundle.WorkflowBundles.recipes
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.caller
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** `workflows` of `GET /automation/`: per deployment of a workflow or of a single recipe, what must be approved. */
class WorkflowDescriptorSpec :
    StringSpec({
        val json = Json { encodeDefaults = true } // as Ktor's json() writes the wire
        val world = "model/worlds/hero.ttrm"

        fun Path.world(change: (String) -> String) = resolve(world).let { it.writeText(change(it.readText())) }

        /** The three recipes; one of them uses [more] too. */
        fun Path.uses(vararg more: String) {
            val operation = """{"kind": "operation", "name": "read_order_block""""
            recipes { it.replace(operation, more.joinToString(", ") + ", " + operation) }
        }

        /** The answer as it is on the wire, for a caller without any role. */
        suspend fun described(
            dir: Path,
            preview: Bundle? = null,
        ): JsonObject {
            val bundles =
                Bundles(
                    "master",
                    PreviewsConfig(emptyList(), 24),
                    BundleSource { WorkflowBundles.checkout(dir, branch = it) },
                    WorkflowBundles.loader(),
                    MemoryBook(),
                )
            if (preview == null) bundles.refresh()
            val descriptor = describe(BundleFixture.sources(bundles), caller("nobody"), preview)
            return json.encodeToJsonElement(Descriptor.serializer(), descriptor).jsonObject
        }

        fun JsonObject.entry(deployment: String): JsonObject =
            this["workflows"]
                ?.jsonArray
                .orEmpty()
                .map { it.jsonObject }
                .single { it["deployment"] == JsonPrimitive(deployment) }

        fun JsonElement.asks() = jsonObject.getValue("asks").jsonArray.map { it.jsonObject }

        fun JsonObject.line() =
            listOf("objectKind", "object", "kind").joinToString(" ") { getValue(it).jsonPrimitive.content }

        "a workflow's deployment names everything that is asked for a run of it, each once, on what is served" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            val entry = described(dir).entry("release_blocked_order")
            entry.keys shouldBe OWN + setOf("deployment", "workflow", "asks")
            entry["workflow"] shouldBe JsonPrimitive("release_blocked_order")
            entry.asks().map { it.line() } shouldContainExactly
                listOf(
                    "workflow release_blocked_order workflow",
                    "workflow release_blocked_order values",
                    "recipe release_comment_block recipe",
                    "recipe release_comment_block values",
                    "recipe release_payment_block recipe",
                    "recipe release_payment_block values",
                    "rule_set who_may_release rule_set",
                    "context payment_history context",
                    "recipe release_stock_block recipe",
                    "recipe release_stock_block values",
                    "workflow format_release workflow",
                    "workflow format_release values",
                    "deployment release_blocked_order deployment",
                )
            entry.asks().map { it.keys }.toSet() shouldBe setOf(setOf("objectKind", "object", "kind", "fingerprint"))

            val bundle = WorkflowBundles.load(dir)
            for (ask in entry.asks()) {
                val (kind, name) = listOf("kind", "object").map { ask.getValue(it).jsonPrimitive.content }
                val fingerprints = bundle.pieces[name]?.manifest?.fingerprints
                ask.getValue("fingerprint").jsonPrimitive.content shouldBe
                    when (kind) {
                        "values" -> fingerprints!!.values
                        "deployment" -> bundle.deploymentFps.getValue(name)
                        "rule_set" -> "sha256:r1"
                        "context" -> "sha256:c1"
                        else -> fingerprints!!.text
                    }
            }
        }

        "a deployment of a single recipe is named with its recipe" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            dir.world {
                it.replaceFirst(
                    "    def grant {",
                    "    def deployment pick_payment { recipe: release_payment_block, " +
                        "run_as: identity.automation_decider }\n    def grant {",
                )
            }
            val answer = described(dir)
            answer.getValue("workflows").jsonArray.map { it.jsonObject["deployment"]!!.jsonPrimitive.content } shouldBe
                listOf("pick_payment", "release_blocked_order")
            val entry = answer.entry("pick_payment")
            entry.keys shouldBe OWN + setOf("deployment", "recipe", "asks")
            entry["recipe"] shouldBe JsonPrimitive("release_payment_block")
            entry.asks().map { it.line() } shouldContainExactly
                listOf(
                    "recipe release_payment_block recipe",
                    "recipe release_payment_block values",
                    "rule_set who_may_release rule_set",
                    "context payment_history context",
                    "deployment pick_payment deployment",
                )
        }

        "a piece that is not served as it is named says so" {
            // The compiled sample names its recipes and has none of them.
            val entry = described(WorkflowBundles.compiled()).entry("release_blocked_order")
            val (not, served) = entry.asks().partition { "served" in it }
            not.map { it.line() } shouldContainExactly
                listOf(
                    "recipe release_comment_block recipe",
                    "recipe release_payment_block recipe",
                    "recipe release_stock_block recipe",
                )
            not.map { it["served"] }.toSet() shouldBe setOf(JsonPrimitive(false))
            served.map { it.line() } shouldContain "workflow release_blocked_order workflow"
        }

        "a deployment whose workflow is not there names it as not served, and its own approval" {
            val dir = WorkflowBundles.compiled()
            dir.world {
                it.replace("workflow: release_blocked_order,\n        run_as", "workflow: gone,\n        run_as")
            }
            val asks = described(dir).entry("release_blocked_order").asks()
            asks.map { it.line() } shouldContainExactly
                listOf("workflow gone workflow", "deployment release_blocked_order deployment")
            asks.first().keys shouldBe setOf("objectKind", "object", "kind", "served")
            asks.first()["served"] shouldBe JsonPrimitive(false)
        }

        "a deployment whose recipe is not there names it as not served, and its own approval" {
            val dir = WorkflowBundles.compiled()
            dir.world {
                it.replaceFirst(
                    "    def grant {",
                    "    def deployment pick { recipe: gone, run_as: identity.automation_decider }\n    def grant {",
                )
            }
            val asks = described(dir).entry("pick").asks()
            asks.map { it.line() } shouldContainExactly listOf("recipe gone recipe", "deployment pick deployment")
            asks.first().keys shouldBe setOf("objectKind", "object", "kind", "served")
        }

        "a deployment that names a piece of the other kind names it as not served" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            dir.world {
                it.replaceFirst(
                    "    def grant {",
                    "    def deployment one { workflow: release_payment_block, run_as: author }\n" +
                        "    def deployment two { recipe: format_release, run_as: author }\n" +
                        "    def grant {",
                )
            }
            val answer = described(dir)
            answer.entry("one").asks().map { it.line() } shouldContainExactly
                listOf("workflow release_payment_block workflow", "deployment one deployment")
            answer.entry("two").asks().map { it.line() } shouldContainExactly
                listOf("recipe format_release recipe", "deployment two deployment")
        }

        "an LLM call and a kind nobody knows are named as they are asked" {
            val dir = WorkflowBundles.compiled()
            // The model has this one, as the current sample's has it.
            val call =
                WorkflowBundles
                    .load(WorkflowBundles.compiledNow())
                    .pieces
                    .getValue("release_comment_block")
                    .manifest.uses
                    .single { it.kind == "llm_call" }
            dir.uses(
                """{"kind": "llm_call", "name": "${call.name}", "fingerprint": "${call.fingerprint}"}""",
                """{"kind": "decision_table", "name": "who_pays", "fingerprint": "sha256:d1"}""",
            )
            val asks = described(dir).entry("release_blocked_order").asks()
            for ((kind, name, fingerprint) in listOf(
                Triple("llm_call", call.name, call.fingerprint),
                Triple("decision_table", "who_pays", "sha256:d1"),
            )) {
                asks.single { it["object"] == JsonPrimitive(name) } shouldBe
                    JsonObject(
                        mapOf("objectKind" to kind, "object" to name, "kind" to kind, "fingerprint" to fingerprint)
                            .mapValues { JsonPrimitive(it.value) },
                    )
            }
        }

        "a kind that is called values does not fail the answer" {
            val dir = WorkflowBundles.compiled()
            dir.uses("""{"kind": "values", "name": "of_nothing", "fingerprint": "sha256:v1"}""")
            described(dir).entry("release_blocked_order").asks().map { it.line() } shouldContain
                "values of_nothing values"
        }

        "a deployment's own properties stand beside what it asks" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            dir.world {
                it.replaceFirst(
                    "    def grant {",
                    "    def deployment plain { workflow: format_release, run_as: author, dry_run: true, " +
                        "enabled: false }\n    def deployment theirs { workflow: format_release, " +
                        "run_as: on_behalf_of, deadline: 90 seconds }\n    def grant {",
                )
            }
            val answer = described(dir)

            fun own(deployment: String) = JsonObject(answer.entry(deployment).filterKeys { it in OWN })
            own("release_blocked_order") shouldBe
                json.parseToJsonElement(
                    """{"runAs": "identity.automation_decider", "user": "gates_writes", "deadline": "PT10M",
                        "enabled": true, "dryRun": false, "review": {"released": "released_sample"}}""",
                )
            own("plain") shouldBe
                json.parseToJsonElement(
                    """{"runAs": "author", "user": null, "deadline": "PT2M", "enabled": false, "dryRun": true,
                        "review": {}}""",
                )
            own("theirs") shouldBe
                json.parseToJsonElement(
                    """{"runAs": "on_behalf_of", "user": null, "deadline": "PT1M30S", "enabled": true,
                        "dryRun": false, "review": {}}""",
                )
        }

        "a disabled deployment is listed too" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            dir.world {
                it.replaceFirst(
                    "    def grant {",
                    "    def deployment off { workflow: format_release, run_as: identity.automation_decider, " +
                        "enabled: false }\n    def grant {",
                )
            }
            described(dir).entry("off").asks().map { it.line() } shouldContainExactly
                listOf(
                    "workflow format_release workflow",
                    "workflow format_release values",
                    "deployment off deployment",
                )
        }

        "of a preview the deployments are the preview's" {
            val dir = WorkflowBundles.compiled().also { it.recipes() }
            val answer = described(dir, preview = WorkflowBundles.load(dir))
            answer["served"] shouldBe JsonNull
            answer.entry("release_blocked_order").asks().size shouldBe 13
        }

        "with no such deployment the array is empty" {
            val bundles = BundleFixture.bundles(BundleSource { BundleFixture.checkout(branch = it) })
            val before = describe(BundleFixture.sources(bundles), caller("nobody"))
            json.encodeToJsonElement(Descriptor.serializer(), before).jsonObject["workflows"] shouldBe
                JsonArray(emptyList())
            bundles.refresh()
            val after = describe(BundleFixture.sources(bundles), caller("nobody"))
            json.encodeToJsonElement(Descriptor.serializer(), after).jsonObject["workflows"] shouldBe
                JsonArray(emptyList())
        }
    })

/** What an entry says of the deployment itself. */
private val OWN = setOf("runAs", "user", "deadline", "enabled", "dryRun", "review")
