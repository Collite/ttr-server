// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.WorkflowBundles.declare
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.AuthorMap
import java.time.Clock
import java.time.Duration
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The bundles the compiler makes load as they are. */
class CompiledBundleLoadSpec :
    StringSpec({
        fun Bundle.processOf(name: String) =
            pieces
                .getValue(name)
                .manifest.workflow!!
                .bpmn.processKey

        "the compiled workflows load, one with decisions and their sets among them" {
            val b = WorkflowBundles.load(WorkflowBundles.compiled())
            b.warnings.shouldBeEmpty()
            b.pieces.keys shouldBe
                setOf(
                    "answer_only",
                    "ask_first",
                    "format_release",
                    "pass_values",
                    "quote_parcel",
                    "rate_parcel",
                    "release_blocked_order",
                    "release_order",
                    "trailing_loop",
                    "trailing_names",
                )
            val decides =
                b.pieces
                    .getValue("release_blocked_order")
                    .steps
                    .filter { it.kind == "decide" }
            decides.map { it.name } shouldBe listOf("comment", "payment", "stock")
            decides.map { it.out?.get("set") } shouldBe List(3) { JsonPrimitive(false) }
        }

        "a key of a request or a result that is not known here is named once, and the workflow loads" {
            val dir = WorkflowBundles.compiled()
            dir.declare("quote_parcel", "request.properties.weight", """{"unit": "kg", "step": 1}""")
            dir.declare("quote_parcel", "result.properties.price", """{"unit": "EUR"}""")
            dir.declare("quote_parcel", "result", """{"minProperties": 1}""")
            val b = WorkflowBundles.load(dir)
            b.warnings shouldContainExactly
                listOf(
                    "workflow quote_parcel: request.weight has the key unit, which is not known here and is passed over",
                    "workflow quote_parcel: request.weight has the key step, which is not known here and is passed over",
                    "workflow quote_parcel: result has the key minProperties, which is not known here and is passed over",
                    "workflow quote_parcel: result.price has the key unit, which is not known here and is passed over",
                )
            b.pieces.keys shouldContain "quote_parcel"
        }

        "a decimal's precision and scale give no warning" {
            val dir = WorkflowBundles.compiled()
            dir.declare("quote_parcel", "request.properties.weight", """{"precision": 19, "scale": 2}""")
            dir.declare("quote_parcel", "result.properties.price", """{"precision": 19, "scale": 2}""")
            WorkflowBundles.load(dir).warnings.shouldBeEmpty()
        }

        "a suffix is taken off the end of an activity's id, also behind a name that ends with an underscore" {
            val b = WorkflowBundles.load(WorkflowBundles.compiled())
            val loop = b.pieces.getValue("trailing_loop")
            val process = b.processOf("trailing_loop")
            loop.stepAt(process, "a___close")?.name shouldBe "a_"
            loop.stepAt(process, "a_")?.kind shouldBe "for_each"
            loop.stepAt(process, "a") shouldBe null
            loop.stepAt("${process}__a_", "b_")?.kind shouldBe "do"
        }

        "a client whose credential may not leave with a callback is loaded, with a warning" {
            val b =
                WorkflowBundles
                    .loader(callbackCredentials = setOf("TTR_CONN_OTHER"))
                    .load(WorkflowBundles.checkout(WorkflowBundles.compiled()), BundleKind.SERVED)
            b.warnings shouldContainExactly
                listOf(
                    "client process_engine: its credential TTR_CONN_PROCESS_ENGINE is not in callbacks.credentials; " +
                        "its callbacks are not sent",
                )
        }

        "the service's own loader refuses what the grammar has cut, and names it" {
            fun refusal(
                file: String,
                change: (String) -> String,
            ): List<String> {
                val dir = WorkflowBundles.compiled()
                dir.resolve(file).let { it.writeText(change(it.readText())) }
                val loader =
                    BundleLoader(AuthorMap(emptyMap()), Clock.systemUTC(), Duration.ofSeconds(120), emptyList())
                return shouldThrow<BundleInvalidException> {
                    loader.load(WorkflowBundles.checkout(dir), BundleKind.SERVED)
                }.diagnostics
            }
            val world = "model/worlds/hero.ttrm"
            val model = "automation/operations.ttrm"
            val cut =
                mapOf(
                    "TTRP-CUT-019" to refusal(model) { "$it\ndef program morning { recipe: release_order }\n" },
                    "TTRP-CUT-026" to refusal(model) { "$it\ndef approval program { }\n" },
                    "TTRP-CUT-023" to
                        refusal(world) {
                            it.replace("order_desk, workflow: release_blocked_order", "order_desk, program: morning")
                        },
                    "TTRP-CUT-020" to
                        refusal(world) { it.replace(" workflow: release_blocked_order,\n", " program: morning,\n") },
                )
            for ((code, findings) in cut) {
                withClue("$code in $findings") { findings.any { code in it } shouldBe true }
            }
        }

        "a lower limit refuses a commit that comes now and not a bundle that is stored" {
            val dir = WorkflowBundles.compiled()
            val stored = MemoryBook()

            fun replica(
                longestStep: Duration,
                book: MemoryBook = stored,
            ) = Bundles(
                "master",
                PreviewsConfig(emptyList(), 24),
                { WorkflowBundles.checkout(dir) },
                WorkflowBundles.loader(longestStep),
                book,
            )
            val id = runBlocking { replica(Duration.ofSeconds(120)).refresh() }.bundle.id
            val lower = replica(Duration.ofSeconds(5))
            lower.follow()
            lower.served?.id shouldBe id
            // Not the served one's slot: what a run is pinned to.
            replica(Duration.ofSeconds(5)).bundle(id)?.id shouldBe id

            val new = replica(Duration.ofSeconds(5), MemoryBook())
            shouldThrow<AutomationException> { runBlocking { new.refresh() } }.code shouldBe ErrorCode.BUNDLE_INVALID
        }
    })
