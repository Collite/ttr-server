// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.tatrman.automation.bundle.BundleFixture.edit
import org.tatrman.automation.bundle.WorkflowBundles.bpmn
import org.tatrman.automation.bundle.WorkflowBundles.editBpmn
import org.tatrman.automation.bundle.WorkflowBundles.manifest
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What a commit's bundles of version 5 become, and every reason to refuse one. */
class WorkflowBundleLoadSpec :
    StringSpec({
        fun Path.replace(
            file: String,
            before: String,
            after: String,
        ) = edit(file) { text ->
            check(before in text) { "$before is not in $file" }
            text.replaceFirst(before, after)
        }

        fun refusal(
            longestStep: Duration = Duration.ofSeconds(120),
            change: Path.() -> Unit,
        ): List<String> {
            val dir = WorkflowBundles.copy().apply(change)
            return shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir, longestStep) }.diagnostics
        }

        "workflows load: a chain, an if, a loop with a process of its own, and a workflow that runs another" {
            val b = WorkflowBundles.load(WorkflowBundles.copy())
            b.warnings.shouldBeEmpty()
            b.pieces.mapValues { (_, p) -> p.processes.mapValues { it.value.keys.toList() } } shouldBe
                mapOf(
                    "release_order" to
                        mapOf(WorkflowBundles.RELEASE_ORDER to listOf("read_type", "release", "read_tail")),
                    "route_order" to mapOf(WorkflowBundles.ROUTE_ORDER to listOf("read_type", "if_1", "release")),
                    "release_all" to
                        mapOf(
                            WorkflowBundles.RELEASE_ALL to listOf("orders", "per_order"),
                            "${WorkflowBundles.RELEASE_ALL}__per_order" to listOf("released"),
                        ),
                    "settle_order" to mapOf(WorkflowBundles.SETTLE_ORDER to listOf("read_type", "answer")),
                    "format_answer" to mapOf(WorkflowBundles.FORMAT_ANSWER to listOf("read_a")),
                )
            val release = b.pieces.getValue("release_order")
            release.bpmn shouldBe WorkflowBundles.copy().resolve(bpmn("release_order")).readText()
            release.processes.getValue(WorkflowBundles.RELEASE_ORDER).getValue("release").let {
                it.operation shouldBe "release_order"
                it.write shouldBe true
                it.retryable shouldBe false
                it.input shouldBe mapOf("order" to StepInput("request.order", set = false))
            }
            b.pieces
                .getValue("settle_order")
                .processes
                .getValue(WorkflowBundles.SETTLE_ORDER)
                .getValue("answer")
                .workflow
                ?.processKey shouldBe WorkflowBundles.FORMAT_ANSWER
        }

        "beside bundles of version 3 the workflows load; nothing of the others is served or stored" {
            val dir = mixed()
            val b = WorkflowBundles.load(dir)
            b.pieces.keys shouldBe setOf("format_answer", "route_order", "settle_order")
            b.recipes.keys.shouldBeEmpty()
            b.passedOver shouldBe setOf("decide_return", "monitor_inbound", "release_order", "settle")
            b.passedOver.forEach {
                b.warnings shouldContain "bundle $it: manifest schemaVersion 3, this Server reads 5; it is not loaded"
            }
            b.warnings shouldContain
                "deployment settle_native_batch: program settle_daily's recipe settle is not loaded; nor is it"
            b.deployments shouldBe emptyMap()
            b.deploymentFps shouldBe emptyMap()
            b.packages.keys
                .filter { ".bundle/" in it }
                .shouldBeEmpty()

            // Another replica loads it from the files stored here, and passes the same bundles over.
            val files = BundleFiles.read(dir, b.passedOver)
            files.map { it.path }.filter { "/settle.bundle/" in it } shouldBe
                listOf("automation/settle/settle.bundle/manifest.json")
            files.count { "/route_order.bundle/" in it.path } shouldBe 2
            BundleFiles.unpacked(files, WorkflowBundles::load).let {
                it.warnings shouldBe b.warnings
                it.pieces.keys shouldBe b.pieces.keys
            }
        }

        "the same commit with a wrong sum in a workflow is refused whole" {
            shouldThrow<BundleInvalidException> {
                WorkflowBundles.load(mixed().apply { edit(bpmn("route_order")) { "$it<!-- edited -->\n" } })
            }.diagnostics shouldBe listOf("bundle route_order: bpmn/route_order.bpmn does not match its sha256")
        }

        "a bundle of version 4, and one of a version still to come, are named and not loaded" {
            for (version in listOf(4, 6)) {
                val dir = WorkflowBundles.copy()
                dir.replace(manifest("route_order"), "\"schemaVersion\": 5", "\"schemaVersion\": $version")
                val b = WorkflowBundles.load(dir)
                b.warnings shouldContainExactly
                    listOf("bundle route_order: manifest schemaVersion $version, this Server reads 5; it is not loaded")
                b.pieces.keys shouldBe setOf("format_answer", "release_all", "release_order", "settle_order")
            }
        }

        "a manifest without a version refuses the commit" {
            refusal { replace(manifest("route_order"), "\"schemaVersion\": 5,", "") } shouldContainExactly
                listOf("bundle route_order: manifest.json has no schemaVersion")
        }

        "of another kind the head is read, and its files are checked" {
            val dir = WorkflowBundles.copy()
            val bundle = dir.resolve("automation/pick_route/pick_route.bundle/islands").createDirectories().parent
            bundle.resolve("islands/a.sql").writeText("SELECT 1")
            bundle.resolve("manifest.json").writeText(
                """{"schemaVersion":5,"kind":"recipe","ttrpVersion":2,"name":"pick_route",
                "fingerprints":{"text":"sha256:a","values":"sha256:b","labels":"sha256:c"},"uses":[],"tests":[],
                "files":[{"path":"islands/a.sql","sha256":"${Fingerprints.sha256("SELECT 1")}"}],
                "recipe":{"anything":"at all"}}""",
            )
            val piece = WorkflowBundles.load(dir).pieces.getValue("pick_route")
            piece.manifest.kind shouldBe "recipe"
            piece.manifest.fingerprints.text shouldBe "sha256:a"
            piece.manifest.workflow.shouldBeNull()
            piece.processes shouldBe emptyMap()

            bundle.resolve("islands/a.sql").writeText("SELECT 2")
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics shouldBe
                listOf("bundle pick_route: islands/a.sql does not match its sha256")
        }

        "a binding this service does not know refuses the commit" {
            refusal { replace(manifest("release_order"), "\"binding\": 1", "\"binding\": 2") } shouldBe
                listOf("bundle release_order: binding 2, this Server reads 1")
        }

        "a file that is not the one named refuses the commit" {
            refusal { edit(bpmn("release_order")) { "$it<!-- edited -->\n" } } shouldBe
                listOf("bundle release_order: bpmn/release_order.bpmn does not match its sha256")
            refusal { resolve(bpmn("release_order")).deleteExisting() } shouldBe
                listOf("bundle release_order: bpmn/release_order.bpmn is missing")
        }

        "a workflow's file is checked against the sum beside it too" {
            refusal {
                val sum = Fingerprints.sha256(resolve(bpmn("release_order")).readText())
                edit(manifest("release_order")) { text ->
                    val at = text.lastIndexOf(sum)
                    text.replaceRange(at, at + sum.length, Fingerprints.sha256("another"))
                }
            } shouldBe listOf("bundle release_order: bpmn/release_order.bpmn does not match its sha256")
        }

        "a file outside the bundle is not read, by its path or by a link" {
            refusal {
                resolve(bpmn("release_order")).copyTo(resolve("automation/release_order/outside.bpmn"))
                replace(manifest("release_order"), "\"path\": \"bpmn/release_order.bpmn", "\"path\": \"../outside.bpmn")
            } shouldBe listOf("bundle release_order: ../outside.bpmn is missing")
            refusal {
                val bpmn = resolve(bpmn("release_order")).parent
                bpmn.moveTo(resolve("elsewhere"))
                bpmn.createSymbolicLinkPointingTo(resolve("elsewhere"))
            } shouldBe listOf("bundle release_order: bpmn/release_order.bpmn is missing")
        }

        "a process whose key is not the manifest's refuses the commit" {
            val other = "wf_release_order_ffffffffffff"
            refusal { editBpmn("release_order") { it.replace(WorkflowBundles.RELEASE_ORDER, other) } } shouldBe
                listOf(
                    "bundle release_order: bpmn/release_order.bpmn has the process $other, which the manifest does not name",
                    "bundle release_order: bpmn/release_order.bpmn has no process ${WorkflowBundles.RELEASE_ORDER}",
                )
        }

        "the process of a loop's rounds is checked as the workflow's own" {
            val body = "${WorkflowBundles.RELEASE_ALL}__per_order"
            refusal {
                editBpmn("release_all") { it.replace("<process id=\"$body\"", "<process id=\"${body}_2\"") }
            } shouldBe
                listOf(
                    "bundle release_all: bpmn/release_all.bpmn has the process ${body}_2, which the manifest does not name",
                    "bundle release_all: bpmn/release_all.bpmn has no process $body",
                )
        }

        "a file that is no BPMN refuses the commit" {
            refusal { editBpmn("release_order") { "not xml" } } shouldBe
                listOf("bundle release_order: bpmn/release_order.bpmn is not BPMN")
        }

        "a workflow that runs one the commit does not have refuses the commit" {
            refusal { resolve("automation/format_answer").toFile().deleteRecursively() } shouldBe
                listOf(
                    "bundle settle_order: step answer runs the workflow format_answer, and the commit has none " +
                        "with the process ${WorkflowBundles.FORMAT_ANSWER}",
                )
        }

        "so does one that runs another version of it, and one that does so inside a loop" {
            refusal {
                replace(manifest("settle_order"), WorkflowBundles.FORMAT_ANSWER, WorkflowBundles.NEXT_FORMAT_ANSWER)
                replace(manifest("release_all"), WorkflowBundles.RELEASE_ORDER, WorkflowBundles.FORMAT_ANSWER)
            } shouldContainExactlyInAnyOrder
                listOf(
                    "bundle settle_order: step answer runs the workflow format_answer, and the commit has none " +
                        "with the process ${WorkflowBundles.NEXT_FORMAT_ANSWER}",
                    "bundle release_all: step per_order/released runs the workflow release_order, and the commit has " +
                        "none with the process ${WorkflowBundles.FORMAT_ANSWER}",
                )
        }

        "a step that may take longer than the longest one refuses the commit, also inside a branch" {
            WorkflowBundles.load(WorkflowBundles.copy()).pieces.size shouldBe 5 // two minutes is the longest allowed
            refusal(Duration.ofSeconds(119)) {} shouldContainExactlyInAnyOrder
                listOf("release_order", "route_order").map {
                    "bundle $it: step release may take 2 minutes, and the longest step this Server allows is 119 s"
                }
            refusal { replace(manifest("route_order"), "\"unit\": \"minutes\"", "\"unit\": \"fortnights\"") } shouldBe
                listOf("bundle route_order: step release has a time-out this Server cannot read: 2 fortnights")
        }

        "two workflows with one process key refuse the commit" {
            refusal {
                editBpmn("route_order") { it.replace(WorkflowBundles.ROUTE_ORDER, WorkflowBundles.RELEASE_ORDER) }
                edit(manifest("route_order")) { it.replace(WorkflowBundles.ROUTE_ORDER, WorkflowBundles.RELEASE_ORDER) }
            } shouldBe
                listOf("the process ${WorkflowBundles.RELEASE_ORDER} is in the bundles release_order and route_order")
        }

        "a bundle whose name is not its folder's, and a workflow without its steps, refuse the commit" {
            refusal { replace(manifest("route_order"), "\"name\": \"route_order\"", "\"name\": \"other\"") } shouldBe
                listOf("bundle route_order: the manifest's name is other")
            refusal { replace(manifest("route_order"), "\"workflow\": {", "\"other\": {") } shouldBe
                listOf("bundle route_order: the manifest has no `workflow`")
        }
    })

/** Four recipes of version 3 with their deployments, and three workflows. */
private fun mixed(): Path {
    val dir = WorkflowBundles.copy()
    listOf("release_order", "release_all").forEach { dir.resolve("automation/$it").toFile().deleteRecursively() }
    copyFixtureTree(BundleFixture.copy(), dir)
    return dir
}
