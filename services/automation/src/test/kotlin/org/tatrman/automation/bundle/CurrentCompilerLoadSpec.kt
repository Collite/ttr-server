// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.bundle.WorkflowBundles.declare
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.RunAsRef
import org.tatrman.automation.workflow.ValuePerformers
import org.tatrman.automation.workflow.WorkflowPieces
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What the compiler of this repository's pin makes loads as it is. */
class CurrentCompilerLoadSpec :
    StringSpec({
        "every workflow loads without a word, by the compiler it names" {
            val b = WorkflowBundles.load(WorkflowBundles.compiledNow())
            b.warnings.shouldBeEmpty()
            b.pieces.keys shouldBe
                setOf("ask_agent", "format_release", "rate_steps", "release_blocked_order", "release_order")
            b.pieces.values
                .map { it.manifest.toolchain }
                .toSet() shouldBe setOf("org.tatrman:ttrp:0.23.1")
        }

        "a workflow that asks an agent for its words loads, and is not performed" {
            val b = WorkflowBundles.load(WorkflowBundles.compiledNow())
            val refused =
                WorkflowPieces.unsupported(b, b.pieces.getValue("ask_agent"), ValuePerformers).shouldNotBeNull()
            refused.code shouldBe RequestErrorCode.WORKFLOW_NOT_SUPPORTED
        }

        "a commit with a recipe's deployment, a grant of each mode and an agent's words loads on two replicas" {
            val dir = WorkflowBundles.compiledNow()
            val world = dir.resolve("model/worlds/hero.ttrm")
            world.writeText(
                world.readText().trimEnd().removeSuffix("}") +
                    """
                    def deployment pick_payment { recipe: release_payment_block, run_as: author }
                    def grant { who: role.order_desk, workflow: rate_steps, as: caller }
                    def grant { who: role.order_desk, workflow: rate_steps, as: on_behalf_of }
                    def grant { who: role.order_desk, workflow: rate_steps, as: author }
                    }
                    """.trimIndent(),
            )
            val book = MemoryBook()

            fun replica() =
                Bundles(
                    "master",
                    PreviewsConfig(emptyList(), 24),
                    { WorkflowBundles.checkout(dir) },
                    WorkflowBundles.loader(),
                    book,
                )
            val first = runBlocking { replica().refresh() }.bundle
            val other = replica().apply { follow() }
            for (b in listOf(first, other.served.shouldNotBeNull())) {
                b.id shouldBe first.id
                b.warnings shouldBe
                    listOf(
                        "deployment pick_payment: it is of the recipe release_payment_block, " +
                            "which cannot be asked for yet",
                    )
                b.worlds.values
                    .single()
                    .workflowGrants
                    .filter { it.workflow == "rate_steps" }
                    .map { it.runAs } shouldBe listOf(RunAsRef.Caller, RunAsRef.OnBehalfOf, RunAsRef.Author)
            }
        }

        "a value computed with 40 digits after the point is not run" {
            val dir = WorkflowBundles.compiledNow()
            dir.declare("rate_steps", "steps.4.out", """{"precision": 38, "scale": 40}""")
            val b = WorkflowBundles.load(dir)
            b.warnings.size shouldBe 1
            b.pieces.getValue("rate_steps").unreadable shouldBe listOf("half")
        }
    })
