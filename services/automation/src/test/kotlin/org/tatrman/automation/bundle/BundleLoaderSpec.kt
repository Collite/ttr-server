// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.tatrman.automation.bundle.BundleFixture.edit
import org.tatrman.automation.identity.GrantDecl
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.identity.Who
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * AU-server S0.2 T1/T2 — `/refresh`'s load over the hartland fixture (`17` §1–§2 + the four `17` bundles,
 * prebuilt): what a commit yields, the fingerprints, and every refusal (`422 bundle-invalid`) naming its finding.
 */
class BundleLoaderSpec :
    StringSpec({
        "the hartland fixture loads: four recipes, eight programs, eleven deployments, the identity, four grants" {
            val b = BundleFixture.load()
            b.warnings.shouldBeEmpty()
            b.recipes.keys shouldBe setOf("decide_return", "monitor_inbound", "release_order", "settle")
            b.programs.keys shouldBe
                setOf(
                    "morning_release",
                    "release_on_placement",
                    "decide_on_request",
                    "decide_catch_up",
                    "inbound_on_receipt",
                    "inbound_daily",
                    "settle_on_document",
                    "settle_daily",
                )
            b.deployments.keys shouldHaveSize 11
            b.worlds.keys shouldBe setOf("demo")
            b.deploymentWorlds.values.toSet() shouldBe setOf("demo")
            val demo = b.worlds.getValue("demo")
            demo.identities.single().let {
                it.name shouldBe "automation_decider"
                it.principal shouldBe "svc-hartland-automation"
                it.credential shouldBe "TTR_CONN_AUTOMATION_DECIDER" // D-132
            }
            demo.executors shouldBe
                mapOf("native" to "native", "n8n" to "n8n_l1", "bpmn" to "camunda_8", "py" to "python_client")
            b.actions.keys shouldContain "expect"
            b.id shouldBe "served:master@0123456789ab"
            b.author shouldBe "po"
            b.loadedAt shouldBe BundleFixture.LOADED_AT
        }

        "a genuinely missing role remains an unimported-reference warning" {
            val root = BundleFixture.copy()
            root.edit("model/er/calendar.ttrm") { it.replace("roles: [dimension]", "roles: [nonexistent_role]") }
            BundleFixture.load(root).warnings.any {
                "ttr/unimported-reference" in it && "nonexistent_role" in it
            } shouldBe true
        }

        "pre-cut deployment findings are distinct and do not repeat the native pseudo-target check" {
            val root = BundleFixture.copy()
            java.nio.file.Files.copy(
                java.nio.file.Path
                    .of("src/test/resources/pre-cut/world.ttrm"),
                root.resolve("model/worlds/demo.ttrm"),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            val findings = shouldThrow<BundleInvalidException> { BundleFixture.load(root) }.diagnostics
            findings.distinct() shouldBe findings
            findings.any { "TTRP-CUT-004" in it } shouldBe true
            findings.none { "is not an executor" in it } shouldBe true
        }

        "every writer evidence variant loads without a model warning, and says what its approvals lack" {
            for (variant in listOf("base", "unqualified", "generated-ids", "obligations", "conflict", "fulfilment")) {
                val root =
                    ApprovalFixture.copyTo(
                        BundleFixture.copy(),
                        unqualified = variant == "unqualified",
                        generatedIds = variant == "generated-ids",
                        obligations = variant in setOf("obligations", "conflict"),
                        obligationConflict = variant == "conflict",
                        fulfilment = variant == "fulfilment",
                    )
                withClue(variant) {
                    val loaded = BundleFixture.load(root)
                    loaded.warnings.shouldBeEmpty()
                    loaded.recipes.mapValues { it.value.coverage.refusal } shouldBe
                        mapOf(
                            "release_order" to null,
                            "monitor_inbound" to null,
                            "settle" to null,
                            "decide_return" to
                                "legacy wired action `decide_way` is not declared in the model; " +
                                "declare it or correct the wiring",
                        )
                    loaded.recipes
                        .getValue("release_order")
                        .coverage.actions.keys
                        .shouldNotBeEmpty()
                }
            }
        }

        "a recipe's islands are read into memory, the decision's route islands included" {
            val r = BundleFixture.load().recipes.getValue("release_order")
            r.recipe.mode shouldBe "per-candidate"
            r.recipe.roles!!
                .routes
                .map { it.name } shouldBe
                listOf("hold_sales", "hold_ar", "release_confirmed", "release")
            r.statements.keys shouldContain "islands/overdue.rows.sql"
            r.statements.keys shouldContain "islands/verdict.release.sql"
            r.statements.getValue("islands/overdue.rows.sql") shouldContain "\"due\" < :as_of"
        }

        "the grants: `who: *` is anyone, `program: *` any program, `as:` the run-as" {
            BundleFixture
                .load()
                .worlds
                .getValue("demo")
                .grants shouldContainExactlyInAnyOrder
                listOf(
                    GrantDecl(Who.Role("ops"), GrantDecl.ANY_PROGRAM, RunAsRef.Named("automation_decider")),
                    GrantDecl(Who.Role("sales_manager"), "release_on_placement", RunAsRef.Named("automation_decider")),
                    GrantDecl(Who.Role("process_owner"), GrantDecl.ANY_PROGRAM, RunAsRef.Named("automation_decider")),
                    GrantDecl(Who.Anyone, "decide_on_request", RunAsRef.Author),
                )
        }

        "fingerprints: sha256, stable across loads and moves, moved by any change" {
            val a = BundleFixture.load()
            a.programFps.values.forEach { it shouldStartWith "sha256:" }
            a.deploymentFps.values.forEach { it shouldStartWith "sha256:" }
            a.modelFp shouldStartWith "sha256:"
            BundleFixture.load().deploymentFps shouldBe a.deploymentFps

            val moved = BundleFixture.copy()
            moved.edit("model/worlds/demo.ttrm") {
                it.replace("    def executor n8n", "\n\n    def executor n8n")
            }
            val m = BundleFixture.load(moved)
            m.deploymentFps shouldBe a.deploymentFps
            m.modelFp shouldNotBe a.modelFp // the model's text did change

            val changed = BundleFixture.copy()
            changed.edit("automation/programs.json") {
                it
                    .replace("\"granularity\": \"parts\"", "\"granularity\": \"islands\"")
                    .replace("\"mode\": \"batch\", \"as_of\": \"run\"", "\"mode\": \"batch\", \"as_of\": \"event\"")
            }
            val c = BundleFixture.load(changed)
            c.deploymentFps.getValue("release_n8n") shouldNotBe a.deploymentFps.getValue("release_n8n")
            c.deploymentFps.getValue("release_py") shouldBe a.deploymentFps.getValue("release_py")
            c.programFps.getValue("morning_release") shouldNotBe a.programFps.getValue("morning_release")
            c.programFps.getValue("release_on_placement") shouldBe a.programFps.getValue("release_on_placement")
        }

        fun refusal(change: java.nio.file.Path.() -> Unit): List<String> {
            val dir = BundleFixture.copy()
            dir.change()
            return shouldThrow<BundleInvalidException> { BundleFixture.load(dir) }.diagnostics
        }

        "a deployment whose program's recipe has no bundle refuses the commit" {
            refusal {
                resolve(
                    "automation/settle/settle.bundle",
                ).toFile().deleteRecursively()
            } shouldContainExactlyInAnyOrder
                listOf(
                    "deployment settle_native_event: program settle_on_document's recipe settle has no bundle",
                    "deployment settle_native_batch: program settle_daily's recipe settle has no bundle",
                )
        }

        "a deployment naming an unknown program refuses the commit" {
            refusal {
                edit("automation/programs.json") {
                    it.replace("\"program\": \"settle_daily\"", "\"program\": \"settle_weekly\"")
                }
            } shouldBe listOf("deployment settle_native_batch: program settle_weekly is not declared")
        }

        "an island whose statement changed after the build refuses the commit" {
            refusal {
                edit("automation/release_order/release_order.bundle/islands/overdue.rows.sql") { "$it-- edited\n" }
            } shouldBe
                listOf("bundle release_order: island overdue — islands/overdue.rows.sql does not match its sha256")
        }

        "a malformed deployment is refused, never dropped silently" {
            val d =
                refusal {
                    edit(
                        "model/worlds/demo.ttrm",
                    ) {
                        it.replaceFirst(
                            "    def executor native",
                            "    def deployment settle { workflow: settle, run_as: identity.automation_decider, " +
                                "dry_run: \"false\" }\n    def executor native",
                        )
                    }
                }
            d.any { it.contains("ttr/automation-deployment-dropped") && it.contains("'settle'") } shouldBe true
        }

        "a deployment on a target that is no executor of its world refuses the commit" {
            refusal {
                edit("automation/programs.json") { it.replace("\"target\": \"bpmn\"", "\"target\": \"camunda\"") }
            } shouldContain "deployment release_bpmn: target camunda is not an executor of world demo"
        }

        "every finding is named at once" {
            refusal {
                resolve("automation/settle/settle.bundle").toFile().deleteRecursively()
                edit("automation/release_order/release_order.bundle/islands/overdue.rows.sql") { "$it-- edited\n" }
                edit("automation/programs.json") {
                    it.replace("\"program\": \"inbound_daily\"", "\"program\": \"inbound_hourly\"")
                }
            } shouldContainExactlyInAnyOrder
                listOf(
                    "bundle release_order: island overdue — islands/overdue.rows.sql does not match its sha256",
                    "deployment inbound_native_batch: program inbound_hourly is not declared",
                    "deployment settle_native_event: program settle_on_document's recipe settle has no bundle",
                    "deployment settle_native_batch: program settle_daily's recipe settle has no bundle",
                )
        }

        "two worlds keep their own identities, grants and executors (review-114: resolved within a world)" {
            val dir = BundleFixture.copy()
            val demo = dir.resolve("model/worlds/demo.ttrm").readText()
            // A second world declaring the same names with other values, and one deployment of its own.
            val other =
                demo
                    .replace("def world demo", "def world other")
                    .replace("\"svc-hartland-automation\"", "\"svc-other-automation\"")
                    .replace("TTR_CONN_AUTOMATION_DECIDER", "TTR_CONN_OTHER_DECIDER")
                    .replace("extends: camunda_8", "extends: n8n_l1")
            dir.resolve("model/worlds/other.ttrm").writeText(other)
            dir.edit("automation/programs.json") {
                it.replace(
                    "\"worlds\": {",
                    """
                    "worlds": {
                        "other": {
                            "grants": [{ "who": "user.olga", "program": "*", "as": "identity.automation_decider" }],
                            "deployments": {
                                "other_bpmn": {
                                    "program": "release_on_placement",
                                    "target": "bpmn",
                                    "run_as": "identity.automation_decider"
                                }
                            }
                        },
                    """.trimIndent(),
                )
            }
            val b = BundleFixture.load(dir)
            b.worlds.keys shouldBe setOf("demo", "other")
            b.deploymentWorlds.getValue("other_bpmn") shouldBe "other"
            b
                .worldOf(b.deployments.getValue("other_bpmn"))!!
                .identities
                .single()
                .credential shouldBe "TTR_CONN_OTHER_DECIDER"
            b
                .worldOf(b.deployments.getValue("release_bpmn"))!!
                .identities
                .single()
                .credential shouldBe "TTR_CONN_AUTOMATION_DECIDER"
            b.targetType(b.deployments.getValue("other_bpmn")) shouldBe "n8n_l1"
            b.targetType(b.deployments.getValue("release_bpmn")) shouldBe "camunda_8"
            b.worlds
                .getValue("demo")
                .grants
                .map { it.who } shouldContain Who.Role("sales_manager")
            b.worlds
                .getValue("other")
                .grants
                .map { it.who } shouldContain Who.User("olga")
            b.worlds
                .getValue("demo")
                .grants
                .map { it.who }
                .contains(Who.User("olga")) shouldBe false
        }

        "a commit without an author refuses the commit: no deployer (D-90)" {
            shouldThrow<BundleInvalidException> {
                BundleFixture.loader().load(
                    BundleFixture.checkout().copy(authorName = "", authorEmail = ""),
                    BundleKind.SERVED,
                )
            }.diagnostics shouldBe listOf("commit 0123456789ab has no author (name or e-mail): no deployer (D-90)")
        }
    })
