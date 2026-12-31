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
                it.writes shouldBe true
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
            b.unread.keys shouldBe b.passedOver.map { "recipe:$it" }.toSet()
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
                it.unread shouldBe b.unread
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
                val sum = Fingerprints.sha256(dir.resolve(manifest("route_order")).readText())
                b.unread shouldBe mapOf("workflow:route_order" to sum)
            }
        }

        "a manifest without a version refuses the commit" {
            refusal { replace(manifest("route_order"), "\"schemaVersion\": 5,", "") } shouldContainExactly
                listOf("bundle route_order: manifest.json has no schemaVersion")
        }

        "of another kind the head is read, and its files are checked" {
            val dir = WorkflowBundles.copy()
            val bundle = dir.recipe("pick_route")
            val piece = WorkflowBundles.load(dir).pieces.getValue("pick_route")
            piece.manifest.kind shouldBe "recipe"
            piece.manifest.fingerprints.text shouldBe "sha256:a"
            piece.manifest.workflow.shouldBeNull()
            piece.processes shouldBe emptyMap()

            bundle.resolve("islands/a.sql").writeText("SELECT 2")
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics shouldBe
                listOf("bundle pick_route: islands/a.sql does not match its sha256")
        }

        "a workflow under the process of the service's own refuses the commit" {
            for (own in listOf("ttr_recipe", "ttr_direct")) {
                refusal {
                    val before = Fingerprints.sha256(resolve(bpmn("route_order")).readText())
                    edit(bpmn("route_order")) { it.replace(WorkflowBundles.ROUTE_ORDER, own) }
                    val after = Fingerprints.sha256(resolve(bpmn("route_order")).readText())
                    edit(manifest("route_order")) {
                        it.replace(WorkflowBundles.ROUTE_ORDER, own).replace(before, after)
                    }
                } shouldBe listOf("bundle route_order: the process $own is the service's own")
            }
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

        "a link inside a bundle is not followed, wherever it leads" {
            // The stored files would be without what a linked folder holds.
            refusal {
                val file = resolve(bpmn("release_order"))
                file.moveTo(file.resolveSibling("real.bpmn"))
                file.createSymbolicLinkPointingTo(file.resolveSibling("real.bpmn"))
            } shouldBe listOf("bundle release_order: bpmn/release_order.bpmn is missing")
            refusal {
                val folder = resolve(bpmn("release_order")).parent
                folder.moveTo(folder.resolveSibling("real"))
                folder.createSymbolicLinkPointingTo(folder.resolveSibling("real"))
            } shouldBe listOf("bundle release_order: bpmn/release_order.bpmn is missing")
            refusal {
                val file = resolve(manifest("release_order"))
                file.moveTo(file.resolveSibling("real.json"))
                file.createSymbolicLinkPointingTo(file.resolveSibling("real.json"))
            } shouldContain "bundle release_order: no manifest.json"
        }

        "a bundle whose folder is a link refuses the commit, as does one in a linked folder" {
            for (linked in listOf("automation/route_order/route_order.bundle", "automation/route_order")) {
                refusal {
                    resolve(linked).moveTo(resolve("elsewhere"))
                    resolve(linked).createSymbolicLinkPointingTo(resolve("elsewhere"))
                } shouldBe listOf("bundle route_order: ${linked.removePrefix("automation/")} is a link")
            }
            refusal {
                resolve("automation").moveTo(resolve("elsewhere"))
                resolve("automation").createSymbolicLinkPointingTo(resolve("elsewhere"))
            } shouldBe listOf("`automation/` is a link")
        }

        "a call that does not say whether it writes, or what it calls, refuses the commit" {
            for (value in listOf(
                "",
                "\"write\": null,",
                "\"write\": \"true\",",
                "\"write\": \"maybe\",",
                "\"write\": {},",
            )) {
                refusal { replace(manifest("release_order"), "\"write\": true,", value) } shouldBe
                    listOf("bundle release_order: step release does not say whether it writes")
            }
            for (value in listOf("", "\"operation\": \"\",")) {
                refusal { replace(manifest("route_order"), "\"operation\": \"release_order\",", value) } shouldBe
                    listOf("bundle route_order: step release names no operation")
            }
        }

        fun Path.withTask(
            kind: String,
            id: String,
        ) = editBpmn("release_order") {
            it.replace("<endEvent id=\"ttr_end\">", "<$kind id=\"$id\"/><endEvent id=\"ttr_end\">")
        }

        "a call without a name is checked too" {
            refusal {
                edit(manifest("release_order")) { text ->
                    val at = text.indexOf("\"operation\": \"release_order\"")
                    val name = text.lastIndexOf("\"name\": \"release\"", at)
                    text.replaceRange(name, name + "\"name\": \"release\"".length, "\"nme\": \"release\"")
                }
                replace(manifest("release_order"), "\"write\": true,", "")
            } shouldContain "bundle release_order: step release does not say whether it writes"
        }

        "a step the manifest and the file do not both have refuses the commit, also in a loop's round" {
            refusal { replace(manifest("release_order"), "\"name\": \"read_tail\"", "\"name\": \"read_end\"") } shouldBe
                listOf(
                    "bundle release_order: step read_end has no activity in the process ${WorkflowBundles.RELEASE_ORDER}",
                    "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} has the activity read_tail, " +
                        "which is no step of the manifest",
                )
            val body = "${WorkflowBundles.RELEASE_ALL}__per_order"
            refusal { replace(manifest("release_all"), "\"name\": \"released\"", "\"name\": \"other\"") } shouldBe
                listOf(
                    "bundle release_all: step other has no activity in the process $body",
                    "bundle release_all: the process $body has the activity released, which is no step of the manifest",
                )
            refusal {
                editBpmn("release_order") {
                    it.replace("<endEvent id=\"ttr_end\">", "<serviceTask id=\"extra\"/><endEvent id=\"ttr_end\">")
                }
            } shouldBe
                listOf(
                    "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} has the activity extra, " +
                        "which is no step of the manifest",
                )
        }

        "a step whose activity is of another kind refuses the commit" {
            fun swapped(
                name: String,
                step: String,
                from: String,
                to: String,
            ) = refusal {
                editBpmn(name) { text ->
                    val start = text.indexOf("<$from id=\"$step\"")
                    check(start >= 0) { "$step is no $from in $text" }
                    val tag = text.indexOf('>', start)
                    val end = if (text[tag - 1] == '/') tag else text.indexOf("</$from>", start)
                    text
                        .replaceRange(
                            end,
                            end + (
                                if (end ==
                                    tag
                                ) {
                                    0
                                } else {
                                    "</$from>".length
                                }
                            ),
                            if (end == tag) "" else "</$to>",
                        ).replaceRange(start, start + "<$from".length, "<$to")
                }
            }
            swapped("release_order", "read_tail", "serviceTask", "callActivity") shouldBe
                listOf(
                    "bundle release_order: the call read_tail has an activity of another kind in the process " +
                        WorkflowBundles.RELEASE_ORDER,
                )
            swapped("settle_order", "answer", "callActivity", "serviceTask") shouldBe
                listOf(
                    "bundle settle_order: the do answer has an activity of another kind in the process " +
                        WorkflowBundles.SETTLE_ORDER,
                )
        }

        "a loop without the task after it refuses the commit" {
            refusal { editBpmn("release_all") { it.replace("per_order__close", "per_order_close") } } shouldBe
                listOf(
                    "bundle release_all: the loop per_order has no task per_order__close in the process " +
                        WorkflowBundles.RELEASE_ALL,
                    "bundle release_all: the process ${WorkflowBundles.RELEASE_ALL} has the activity " +
                        "per_order_close, which is no step of the manifest",
                )
        }

        "a task that waits for no call answered later refuses the commit" {
            for (id in listOf("extra", "extra__wait", "read_tail__wait")) {
                refusal { withTask("receiveTask", id) } shouldBe
                    listOf(
                        "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} waits at $id, " +
                            "which belongs to no call that is answered later",
                    )
            }
        }

        fun answeredLater(vararg steps: String) =
            steps.map {
                "bundle release_order: step $it is answered later, and this Server makes no such call"
            }

        "a call that is answered later refuses the commit; the task that waits for it is no second reason" {
            refusal {
                edit(manifest("release_order")) { it.replace("\"mode\": \"sync\"", "\"mode\": \"async\"") }
                withTask("receiveTask", "read_tail__wait")
            } shouldBe answeredLater("read_type", "release", "read_tail")
        }

        "a second task of a call that is answered at once refuses the commit: the call would be made twice" {
            refusal { withTask("serviceTask", "read_tail__done") } shouldBe
                listOf(
                    "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} has the activity " +
                        "read_tail__done, which is no step of the manifest",
                )
        }

        "every other kind of task refuses the commit" {
            for (kind in listOf("task", "userTask", "scriptTask", "sendTask", "manualTask", "businessRuleTask")) {
                refusal { withTask(kind, "extra") } shouldBe
                    listOf(
                        "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} has the task extra, " +
                            "which is of a kind no step has",
                    )
            }
        }

        "a task of a step is found by the end of its id, whatever the step is called" {
            val end = "<endEvent id=\"ttr_end\">"

            fun with(task: String): List<String> =
                refusal {
                    edit(manifest("release_order")) {
                        it
                            .replace("\"read_tail\"", "\"a_\"")
                            .replace("\"mode\": \"sync\"", "\"mode\": \"async\"")
                    }
                    editBpmn("release_order") {
                        it
                            .replace("\"read_tail\"", "\"a_\"")
                            .replace(end, "<serviceTask id=\"$task\"/>$end")
                    }
                }
            val calls = answeredLater("read_type", "release", "a_")
            with("a___done") shouldBe calls
            with("a___other") shouldBe
                listOf(
                    "bundle release_order: the process ${WorkflowBundles.RELEASE_ORDER} has the activity a___other, " +
                        "which is no step of the manifest",
                ) + calls
        }

        "two steps of one name, a step without a name and one of an unknown kind refuse the commit" {
            refusal {
                replace(
                    manifest("release_order"),
                    "\"name\": \"read_tail\"",
                    "\"name\": \"read_type\"",
                )
            } shouldBe
                listOf("bundle release_order: step read_type is there twice")
            // The name of a round's step counts in the whole workflow.
            refusal { replace(manifest("release_all"), "\"name\": \"released\"", "\"name\": \"orders\"") } shouldBe
                listOf("bundle release_all: step orders is there twice")
            for (value in listOf("\"nme\": \"read_tail\"", "\"name\": \" \"")) {
                refusal { replace(manifest("release_order"), "\"name\": \"read_tail\"", value) } shouldBe
                    listOf("bundle release_order: the call at read_tail has no name")
            }
            refusal { replace(manifest("settle_order"), "\"kind\": \"call\"", "\"kind\": \"cal\"") } shouldBe
                listOf("bundle settle_order: step read_type is of the kind cal, which is not known")
        }

        "a return whose end the file does not have refuses the commit" {
            refusal {
                replace(
                    manifest("release_order"),
                    "\"id\": \"ttr_return_1\"",
                    "\"id\": \"ttr_return_2\"",
                )
            } shouldBe
                listOf(
                    "bundle release_order: the return ttr_return_2 has no end event in the process " +
                        WorkflowBundles.RELEASE_ORDER,
                )
            refusal {
                replace(
                    manifest("release_order"),
                    "\"id\": \"ttr_return_1\"",
                    "\"di\": \"ttr_return_1\"",
                )
            } shouldBe
                listOf("bundle release_order: a return has no id")
        }

        "a bundle of a kind this service does not know is named and not loaded" {
            val dir = WorkflowBundles.copy()
            dir.replace(manifest("route_order"), "\"kind\": \"workflow\"", "\"kind\": \"wrkflow\"")
            val b = WorkflowBundles.load(dir)
            b.warnings shouldContainExactly listOf("bundle route_order: kind wrkflow is not known; it is not loaded")
            b.unread.keys shouldBe setOf("wrkflow:route_order")
            b.pieces.keys shouldBe setOf("format_answer", "release_all", "release_order", "settle_order")
        }

        "a deployment of a recipe of version 5 is served with a warning, and the registry says why it cannot run" {
            val dir = mixed()
            dir.resolve("automation/settle").toFile().deleteRecursively()
            dir.recipe("settle")
            val b = WorkflowBundles.load(dir)
            b.warnings shouldContain
                "deployment settle_native_batch: program settle_daily's recipe settle cannot be evaluated by this Server yet"
            Registry(ExecutorType.builtin()).cell(b, b.deployments.getValue("settle_native_batch")).reason shouldBe
                "recipe settle of program settle_daily cannot be evaluated by this Server yet"
        }

        "a deployment whose program names a workflow as its recipe refuses the commit" {
            shouldThrow<BundleInvalidException> {
                WorkflowBundles.load(
                    mixed().apply {
                        edit("automation/programs.json") {
                            it.replace("\"recipe\": \"settle\"", "\"recipe\": \"route_order\"")
                        }
                    },
                )
            }.diagnostics shouldContain
                "deployment settle_native_batch: program settle_daily's recipe route_order has no bundle"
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

        "a number of sends that is none refuses the commit, and `none` is one send" {
            fun retry(value: String): Path.() -> Unit =
                { replace(manifest("route_order"), "\"retryable\"", "\"retry\": $value, \"retryable\"") }
            for (bad in listOf("0", "-1", "2.5", "\"3\"", "\"often\"")) {
                refusal(change = retry(bad)) shouldBe
                    listOf(
                        "bundle route_order: step read_type has a number of sends this Server cannot read: " +
                            bad.trim('"'),
                    )
            }
            for ((good, sends) in listOf("\"none\"" to 1, "4" to 4)) {
                val b = WorkflowBundles.load(WorkflowBundles.copy().apply(retry(good)))
                b.pieces
                    .getValue("route_order")
                    .steps
                    .first { it.path == "read_type" }
                    .sends shouldBe sends
            }
        }

        "a workflow with the process key of another refuses the commit" {
            refusal {
                editBpmn("route_order") { it.replace(WorkflowBundles.ROUTE_ORDER, WorkflowBundles.RELEASE_ORDER) }
                edit(manifest("route_order")) { it.replace(WorkflowBundles.ROUTE_ORDER, WorkflowBundles.RELEASE_ORDER) }
            } shouldBe
                listOf("bundle route_order: the key of its process is not one of the workflow route_order")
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

/** A recipe of version 5 with one file, as `automation/<name>/<name>.bundle`; answers the bundle's folder. */
private fun Path.recipe(name: String): Path {
    val bundle = resolve("automation/$name/$name.bundle/islands").createDirectories().parent
    bundle.resolve("islands/a.sql").writeText("SELECT 1")
    val values = Fingerprints.sha256("ttrp-recipe-values/1\n") // no parameter
    bundle.resolve("manifest.json").writeText(
        """{"schemaVersion":5,"kind":"recipe","ttrpVersion":2,"name":"$name",
        "fingerprints":{"text":"sha256:a","values":"$values","labels":"sha256:c"},"uses":[],"tests":[],
        "files":[{"path":"islands/a.sql","sha256":"${Fingerprints.sha256("SELECT 1")}"}],
        "islands":[],"recipe":{"roles":{},"decision":{}}}""",
    )
    return bundle
}
