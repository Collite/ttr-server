// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.config.PreviewsConfig
import java.time.Duration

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

        "a suffix is taken off the end of an activity's id, also behind a name that ends with an underscore" {
            val b = WorkflowBundles.load(WorkflowBundles.compiled())
            val loop = b.pieces.getValue("trailing_loop")
            val process = b.processOf("trailing_loop")
            loop.stepAt(process, "a___close")?.name shouldBe "a_"
            loop.stepAt(process, "a_")?.kind shouldBe "for_each"
            loop.stepAt(process, "a") shouldBe null
            loop.stepAt("${process}__a_", "b_")?.kind shouldBe "do"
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
