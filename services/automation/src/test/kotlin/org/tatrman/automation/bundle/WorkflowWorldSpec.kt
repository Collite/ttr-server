// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.tatrman.automation.api.approvalWorlds
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.Who
import org.tatrman.automation.identity.WorkflowGrantDecl
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What the loader takes from a world for the requests of workflows. */
class WorkflowWorldSpec :
    StringSpec({
        val world = "model/worlds/hero.ttrm"

        fun load(change: (String) -> String): Bundle {
            val dir = WorkflowBundles.compiled()
            dir.resolve(world).let { file ->
                val before = file.readText()
                file.writeText(change(before))
            }
            return WorkflowBundles.load(dir)
        }
        val asWritten = load { it }

        fun fingerprint(b: Bundle) = b.deploymentFps.getValue("release_blocked_order")

        "the clients, the deployments and the grants of a world are there" {
            val scope = asWritten.worlds.values.single()
            scope.clients.map { it.keycloakClient } shouldContainExactly listOf("process-engine")
            scope.workflowDeployments.map { it.qname.name } shouldContainExactly listOf("release_blocked_order")
            scope.workflowGrants shouldContainExactly
                listOf(
                    WorkflowGrantDecl(
                        Who.Role("order_desk"),
                        "release_blocked_order",
                        RunAsRef.Named("automation_decider"),
                    ),
                )
        }

        "every property of a deployment is in its fingerprint, a comment is not" {
            val changes =
                mapOf(
                    "workflow" to
                        (
                            "workflow: release_blocked_order,\n        run_as" to
                                "workflow: release_order,\n        run_as"
                        ),
                    "run_as" to
                        ("run_as: identity.automation_decider,\n        user: gates_writes" to "run_as: author"),
                    "user" to ("user: gates_writes,\n" to "\n"),
                    "deadline" to ("10 minutes" to "11 minutes"),
                    "review" to ("review: { released: released_sample }" to "review: { withheld: released_sample }"),
                    "dry_run" to ("deadline: 10 minutes" to "deadline: 10 minutes, dry_run: true"),
                    "enabled" to ("deadline: 10 minutes" to "deadline: 10 minutes, enabled: false"),
                )
            val all =
                changes.map { (what, change) ->
                    withClue(what) {
                        fingerprint(load { it.replaceFirst(change.first, change.second) })
                            .also { it shouldNotBe fingerprint(asWritten) }
                    }
                }
            all.toSet().size shouldBe all.size
            fingerprint(
                load {
                    it
                        .replaceFirst("        user: gates_writes,\n", "")
                        .replaceFirst("deadline: 10 minutes", "deadline: 10 minutes, user: gates_writes")
                },
            ) shouldBe fingerprint(asWritten)
            fingerprint(load { it.replace("def deployment", "// a comment\n    def deployment") }) shouldBe
                fingerprint(asWritten)
        }

        "a deployment moved to another world has another fingerprint: a name there may be another principal's" {
            fingerprint(load { it.replace("def world hero", "def world other") }) shouldNotBe fingerprint(asWritten)
        }

        "the target, and a property this service does not know, are in a deployment's fingerprint too" {
            val written =
                asWritten.worlds.values
                    .single()
                    .workflowDeployments
                    .single()
            val later = "later" to written.properties.first().second
            listOf(
                written,
                written.copy(target = "engine"),
                written.copy(target = "elsewhere"),
                written.copy(properties = written.properties + later),
            ).map { Fingerprints.deployment("hero", it, emptyMap()) }.toSet().size shouldBe 4
        }

        "an approval speaks for the worlds whose deployments need it" {
            for ((kind, name) in listOf(
                "workflow" to "release_blocked_order",
                "workflow" to "format_release",
                "recipe" to "release_stock_block",
                "deployment" to "release_blocked_order",
            )) {
                withClue(name) { approvalWorlds(asWritten, kind, name).map { it.name } shouldBe listOf("hero") }
            }
            approvalWorlds(asWritten, "workflow", "ask_first") shouldBe emptyList()
        }

        "everything a workflow reaches is asked for, at any depth, and once" {
            fun piece(
                name: String,
                kind: String,
                vararg uses: Pair<String, String>,
                texts: Map<String, String> = emptyMap(),
            ) = name to
                LoadedPiece(
                    PieceManifest(
                        5,
                        kind,
                        name = name,
                        fingerprints = ManifestFingerprints("t-$name", "v-$name"),
                        uses = uses.map { (k, n) -> PieceUse(k, n, texts[n] ?: "t-$n") },
                        files = emptyList(),
                    ),
                )

            fun asked(vararg pieces: Pair<String, LoadedPiece>) =
                NeededApprovals.of(pieces.first().second, pieces.toMap()).map {
                    "${it.kind} ${it.name} ${it.fingerprint}" + if (it.served) "" else " not served"
                }
            asked(
                piece("a", "workflow", "workflow" to "b", "recipe" to "r", "operation" to "o", "closed_list" to "l"),
                piece("b", "workflow", "workflow" to "c", "recipe" to "r"),
                piece(
                    "c",
                    "workflow",
                    "recipe" to "s",
                    "workflow" to "gone",
                    "template_list" to "m",
                    "new_kind" to "n",
                ),
                piece("r", "recipe", "rule_set" to "rules", "context" to "history", "llm_call" to "ask"),
                piece("s", "recipe", "rule_set" to "rules", "recipe" to "r", texts = mapOf("r" to "t-older")),
            ) shouldContainExactly
                listOf(
                    "workflow a t-a",
                    "values a v-a",
                    "workflow b t-b",
                    "values b v-b",
                    "workflow c t-c",
                    "values c v-c",
                    "recipe s t-s",
                    "values s v-s",
                    "rule_set rules t-rules",
                    "recipe r t-older not served",
                    "workflow gone t-gone not served",
                    "new_kind n t-n",
                    "recipe r t-r",
                    "values r v-r",
                    "context history t-history",
                    "llm_call ask t-ask",
                )
        }

        "a deployment of a workflow that is not there loads with a warning" {
            load { it.replace("workflow: release_blocked_order,\n        run_as", "workflow: gone,\n        run_as") }
                .warnings shouldContain
                "deployment release_blocked_order: the workflow gone is not loaded; it cannot be asked for"
        }

        "a deadline of no time refuses the commit" {
            shouldThrow<BundleInvalidException> { load { it.replace("deadline: 10 minutes", "deadline: 0 minutes") } }
        }

        "one client id in two worlds, and one deployment's name in two, refuse the commit" {
            val dir = WorkflowBundles.compiled()
            val text = dir.resolve(world).readText()
            dir.resolve("model/worlds/other.ttrm").writeText(text.replace("def world hero", "def world other"))
            val findings = shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics
            findings shouldContain "deployment release_blocked_order: declared twice"
            findings shouldContain "the client process-engine is declared twice (process_engine, process_engine)"
        }
    })
