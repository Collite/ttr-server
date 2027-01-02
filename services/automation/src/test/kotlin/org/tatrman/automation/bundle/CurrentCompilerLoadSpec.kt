// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.journal.VerdictTable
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
            b.pieces.filterValues { it.manifest.kind == PieceManifest.WORKFLOW }.keys shouldBe
                setOf(
                    "ask_agent",
                    "ask_kind",
                    "ask_parts",
                    "block_words",
                    "change_after",
                    "change_each",
                    "change_inside",
                    "change_order",
                    "checked_block",
                    "count_lines",
                    "decide_blocks",
                    "decide_by_switch",
                    "decide_given",
                    "decide_line",
                    "decide_lines",
                    "decide_notices",
                    "decide_payment",
                    "decide_state",
                    "decide_twice",
                    "decide_typed",
                    "decide_wish",
                    "format_release",
                    "given_each",
                    "judge_each",
                    "line_inside",
                    "lines_inside",
                    "lines_of_each",
                    "nothing_each",
                    "one_of_a_set",
                    "pass_words",
                    "rate_steps",
                    "release_blocked_order",
                    "release_each",
                    "release_lines",
                    "release_lines_inside",
                    "release_order",
                    "try_block",
                    "two_blocks",
                    "words_passed",
                    "write_inside",
                    "write_note",
                    "write_once",
                    "write_release",
                    "write_settle",
                )
            b.pieces.values
                .map { it.manifest.toolchain }
                .toSet() shouldBe setOf("org.tatrman:ttrp:0.23.7")
        }

        "a recipe loads with its statements; one that is missing or is not the manifest's refuses the commit" {
            val b = WorkflowBundles.load(WorkflowBundles.compiledNow())
            b.pieces.filterValues { it.recipe != null }.keys shouldBe
                setOf(
                    "block_before",
                    "clerk_block",
                    "line_fits",
                    "missing_given",
                    "notify_block",
                    "order_seen_before",
                    "release_comment_block",
                    "release_payment_block",
                    "release_stock_block",
                    "still_blocked",
                    "switch_block",
                    "wish_block",
                )
            b.pieces.values
                .mapNotNull { it.recipe?.recipe }
                .filterNot(VerdictTable::fits)
                .shouldBeEmpty()
            val payment = b.pieces.getValue("release_payment_block").recipe!!
            payment.recipe.keyColumns shouldBe listOf("block_id")
            payment.decision!!.parts.map { it.columns.size } shouldBe listOf(4, 4)
            payment.statement(payment.decision!!.combine.file) shouldStartWith "WITH "
            b.pieces
                .getValue("switch_block")
                .recipe!!
                .decision shouldBe null

            fun refusal(change: (Path) -> Unit): List<String> {
                val dir = WorkflowBundles.compiledNow()
                change(dir.resolve("automation/line_fits/line_fits.bundle"))
                return shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics
            }
            val part = "parts/p_928e114d.sql"
            refusal { it.resolve(part).writeText("SELECT 1") } shouldBe
                listOf("bundle line_fits: $part does not match its sha256")
            refusal { it.resolve(part).deleteExisting() } shouldBe listOf("bundle line_fits: $part is missing")

            fun Path.manifest(change: (String) -> String) =
                resolve("manifest.json").let { it.writeText(change(it.readText())) }
            // The list of the files is right, and the part names another sum.
            refusal {
                it.manifest { m ->
                    m.replaceAfterLast("\"$part\"", m.substringAfterLast("\"$part\"").replaceFirst("6d366b", "000000"))
                }
            } shouldBe
                listOf("bundle line_fits: $part does not match its sha256")
            refusal { it.manifest { m -> m.replace("\"recipe\": {", "\"other\": {") } }.single() shouldStartWith
                "bundle line_fits: manifest.json is not a manifest"
            refusal {
                it.manifest { m ->
                    m.replace("\"p_928e114d\"", "\"gone\"").replaceFirst("\"name\": \"gone\"", "\"name\": \"other\"")
                }
            } shouldBe
                listOf("bundle line_fits: its decision reads the part gone, which is not there")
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
                b.warnings shouldBe emptyList()
                b.worlds.values
                    .single()
                    .workflowGrants
                    .filter { it.name == "rate_steps" }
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
