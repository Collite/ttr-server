// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.coroutines.runBlocking
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.bundle.WorkflowBundles.bpmn
import org.tatrman.automation.bundle.WorkflowBundles.editBpmn
import org.tatrman.automation.bundle.WorkflowBundles.manifest
import org.tatrman.automation.bundle.WorkflowBundles.rewrite
import org.tatrman.automation.config.PreviewsConfig
import org.tatrman.automation.identity.Caller
import org.tatrman.automation.identity.TokenKind
import org.tatrman.automation.workflow.DirectProcess
import org.tatrman.automation.workflow.SingleRecipe
import java.nio.file.Path
import kotlin.io.path.moveTo
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/** A workflow's file is taken as the compiler writes it, and under the key that belongs to it. */
class WorkflowFileSpec :
    StringSpec({
        val loop = "trailing_loop"
        val key = "wf_trailing_loop_c4498910ac36"

        fun String.with(
            before: String,
            after: String,
        ): String {
            check(before in this) { "$before is not there" }
            return replaceFirst(before, after)
        }

        fun findings(dir: Path): List<String> =
            shouldThrow<BundleInvalidException> { WorkflowBundles.load(dir) }.diagnostics

        fun keyIn(bundle: Bundle) =
            bundle.pieces
                .getValue(loop)
                .manifest.workflow!!
                .bpmn.processKey

        /** What is said of the file of [name] when [change] is all that is wrong with it. */
        fun refused(
            name: String = loop,
            from: () -> Path = { WorkflowBundles.compiled() },
            change: (String) -> String,
        ): String {
            val found = findings(from().apply { rewrite(name, change) })
            found shouldHaveSize 1
            found.single() shouldNotContain "zzz"
            return found.single()
        }

        "every file the compiler wrote loads, and so do those written by hand" {
            for (dir in listOf(WorkflowBundles.compiled(), WorkflowBundles.compiledNow(), WorkflowBundles.copy())) {
                WorkflowBundles.load(dir).pieces.size shouldNotBe 0
            }
        }

        // ---- the key ----

        val another = { text: String ->
            text.with(
                "blocks__gate\" targetRef=\"a_",
                "blocks__gate\" targetRef=\"count_",
            )
        }

        "a key whose digits are not those of the file refuses the commit" {
            findings(WorkflowBundles.compiled().apply { editBpmn(loop, another) }) shouldBe
                listOf("bundle trailing_loop: the key of bpmn/trailing_loop.bpmn does not belong to what is in it")
        }

        "another file has another key, and loads under it" {
            val dir = WorkflowBundles.compiled().apply { rewrite(loop, another) }
            val b = WorkflowBundles.load(dir)
            val now = keyIn(b)
            now shouldNotBe key
            b.pieces
                .getValue(loop)
                .processes.keys shouldBe setOf(now, "${now}__a_")
        }

        "of two commits with two files under one key the second is refused" {
            keyIn(WorkflowBundles.load(WorkflowBundles.compiled())) shouldBe
                key
            findings(WorkflowBundles.compiled().apply { editBpmn(loop, another) }).single() shouldContain
                "the key of bpmn/trailing_loop.bpmn does not belong"
        }

        "the key of a round that is not the workflow's and the loop's name refuses the commit" {
            for (other in listOf("wf_trailing_loop_000000000000__a_", "${key}__b_", "wf_zzz")) {
                val dir = WorkflowBundles.compiled()
                dir.resolve(manifest(loop)).let { it.writeText(it.readText().replace("${key}__a_", other)) }
                dir.rewrite(loop) { it.replace("${key}__a_", other) }
                findings(dir) shouldBe
                    listOf(
                        "bundle trailing_loop: the key of a round is not made of the workflow's key and the loop's name",
                    )
            }
        }

        "a key that does not have the workflow's name, or no digits, refuses the commit" {
            for (other in listOf(
                "wf_another_c4498910ac36",
                "wf_trailing_loop",
                "zzz",
                "wf_trailing_loop_C4498910AC36",
            )) {
                val dir = WorkflowBundles.compiled()
                dir.resolve(manifest(loop)).let { it.writeText(it.readText().replace(key, other)) }
                dir.editBpmn(loop) { it.replace(key, other) }
                findings(dir) shouldBe
                    listOf("bundle trailing_loop: the key of its process is not one of the workflow trailing_loop")
            }
        }

        // ---- what is in the file ----

        val begin = "<startEvent id=\"ttr_begin\" />"
        val task =
            "<serviceTask camunda:asyncBefore=\"true\" " +
                "camunda:delegateExpression=\"${'$'}{ttrStep}\" id=\"blocks\" />"
        val done = "<camunda:executionListener event=\"start\" expression=\"${'$'}{ttrRuns.done(execution)}\" />"
        val gate = "<exclusiveGateway default=\"blocks__gate_ok\" id=\"blocks__gate\" />"
        val gateIn = "<sequenceFlow id=\"blocks__gate_in\" sourceRef=\"blocks\" targetRef=\"blocks__gate\""
        val failed = "${'$'}{ttr_blocks_outcome == 'failed'"
        val rounds =
            "<multiInstanceLoopCharacteristics camunda:collection=\"${'$'}{ttrSets.of(execution)}\" " +
                "camunda:elementVariable=\"ttr_item\" isSequential=\"true\" />"

        fun String.without(pattern: String): String {
            val found = Regex(pattern, RegexOption.DOT_MATCHES_ALL).find(this)
            return removeRange(checkNotNull(found) { "$pattern is not there" }.range)
        }

        /** What is changed in the file, and the line the finding names. */
        val cases =
            mapOf<String, Pair<Int, (String) -> String>>(
                "an element that is not on the list" to
                    (4 to { it.with(begin, "<documentation>zzz</documentation>$begin") }),
                "an element that is not on the list, among the extensions" to
                    (26 to { it.with("<camunda:in ", "<camunda:properties /><camunda:in ") }),
                "an element of another namespace" to
                    (4 to { it.with(begin, "<z:note xmlns:z=\"urn:zzz\" />$begin") }),
                "an element without a namespace" to
                    (4 to { it.with(begin, "$begin<startEvent xmlns=\"\" id=\"ttr_start\" />") }),
                "a listed element at another place" to
                    (75 to { it.with("<timerEventDefinition ", "<extensionElements /><timerEventDefinition ") }),
                "another element under a listed id" to
                    (4 to { it.with(begin, begin.replace("startEvent", "intermediateThrowEvent")) }),
                "a second process under one key" to
                    (
                        114 to {
                            val second = it.substring(it.lastIndexOf("  <process "), it.lastIndexOf("</definitions>"))
                            it.with("</definitions>", "$second</definitions>")
                        }
                    ),
                "a gateway outside the steps" to (4 to { it.with(begin, "$begin$gate") }),
                "a second listener at an end" to (62 to { it.with(done, done + done) }),
                "an end without its listener" to
                    (
                        61 to
                            {
                                it
                                    .with(
                                        "<endEvent id=\"ttr_return_1\">",
                                        "<endEvent id=\"ttr_return_1\"/><x>",
                                    ).without("<x>.*?</endEvent>")
                            }
                    ),
                "a listener at the last end" to
                    (
                        73 to {
                            it.with(
                                "<endEvent id=\"ttr_finish\" />",
                                "<endEvent id=\"ttr_finish\"><extensionElements>$done</extensionElements></endEvent>",
                            )
                        }
                    ),
                "a loop without its rounds" to (24 to { it.with(rounds, "") }),
                "a call of a workflow with rounds" to
                    (
                        89 to {
                            it.with(
                                "</extensionElements>\n    </callActivity>",
                                "</extensionElements>$rounds</callActivity>",
                            )
                        }
                    ),
                "a second process of steps" to
                    (
                        6 to
                            {
                                it.with(
                                    "<subProcess id=\"ttr_steps\">",
                                    "<subProcess id=\"zzz\" /><subProcess id=\"ttr_steps\">",
                                )
                            }
                    ),
                "a file without the timer" to (3 to { it.without("<boundaryEvent .*?</boundaryEvent>") }),
                "two elements of one id" to (11 to { it.with(gate, gate + gate) }),
                // attributes
                "an attribute that is not on the list" to (
                    9 to {
                        it.with(
                            task,
                            task.with("id=", "name=\"zzz\" id="),
                        )
                    }
                ),
                "an attribute of the engine's that is not on the list" to
                    (9 to { it.with(task, task.with("id=", "camunda:jobPriority=\"5\" id=")) }),
                "an attribute of another namespace" to
                    (9 to { it.with(task, task.with("id=", "xmlns:z=\"urn:zzz\" z:note=\"1\" id=")) }),
                "a listed attribute at another element" to
                    (11 to { it.with("<exclusiveGateway ", "<exclusiveGateway camunda:asyncBefore=\"true\" ") }),
                "a listed attribute that is missing" to
                    (9 to { it.with(task, task.with("camunda:asyncBefore=\"true\" ", "")) }),
                "a listed attribute without its namespace" to
                    (9 to { it.with(task, task.with("camunda:asyncBefore", "asyncBefore")) }),
                "another target namespace" to (2 to { it.with("http://tatrman.org/ttr-w", "urn:zzz") }),
                "another time to live" to (
                    3 to {
                        it.with(
                            "historyTimeToLive=\"P30D\"",
                            "historyTimeToLive=\"P31D\"",
                        )
                    }
                ),
                "a process that cannot be started" to
                    (3 to { it.with("isExecutable=\"true\"", "isExecutable=\"false\"") }),
                "another value of asyncBefore" to (9 to { it.with(task, task.with("\"true\"", "\"false\"")) }),
                "another delegate" to (9 to { it.with(task, task.with("ttrStep", "zzz")) }),
                "another default way" to
                    (11 to { it.with("default=\"blocks__gate_ok\"", "default=\"blocks__gate_end\"") }),
                "another event of a listener" to (21 to { it.with("event=\"start\"", "event=\"end\"") }),
                "a loop that calls another process" to
                    (24 to { it.with("calledElement=\"${key}__a_\"", "calledElement=\"$key\"") }),
                "a workflow called by its name" to
                    (89 to { it.with("${'$'}{ttrRuns.called(execution)}", "wf_release_blocked_order_21f37ff2d6fc") }),
                "another mapping of what is handed on" to (24 to { it.with("{ttrRound}", "{zzz}") }),
                "another business key" to (26 to { it.with("execution.processBusinessKey", "zzz") }),
                "another collection" to (28 to { it.with("ttrSets.of(execution)", "zzz") }),
                "another name for a round's element" to (28 to { it.with("\"ttr_item\"", "\"zzz\"") }),
                "rounds that are not one after another" to
                    (28 to { it.with("isSequential=\"true\"", "isSequential=\"false\"") }),
                "another place for the timer" to
                    (74 to { it.with("attachedToRef=\"ttr_steps\"", "attachedToRef=\"blocks\"") }),
                "a timer that ends nothing" to
                    (74 to { it.with("cancelActivity=\"true\"", "cancelActivity=\"false\"") }),
                "a timer that waits for the steps" to
                    (75 to { it.with("camunda:exclusive=\"false\"", "camunda:exclusive=\"true\"") }),
                "another language of an expression" to (13 to { it.with("tFormalExpression", "tExpression") }),
                "an id that no element of a workflow has" to (
                    10 to {
                        it.with(
                            "id=\"blocks__gate_in\"",
                            "id=\"zzz\"",
                        )
                    }
                ),
                "an id with other characters" to (10 to { it.with("id=\"blocks__gate_in\"", "id=\"blocks gate in\"") }),
                "a way from what is no id" to (10 to { it.with("sourceRef=\"blocks\"", "sourceRef=\"zzz zzz\"") }),
                // texts
                "text between the elements" to (3 to { it.with(begin, "zzz$begin") }),
                "text in an element that has none" to
                    (4 to { it.with(begin, "<startEvent id=\"ttr_begin\">zzz</startEvent>") }),
                "a condition of another form" to (13 to { it.with("== 'failed'", "== 'zzz'") }),
                "a condition with more around it" to (13 to { it.with("== 'failed'}", "== 'failed'}${'$'}{zzz}") }),
                "a condition with a blank before it" to (13 to { it.with(">$failed", "> $failed") }),
                "a condition with a blank after it" to (13 to { it.with("$failed}", "$failed} ") }),
                "a condition with a line end before it" to (13 to { it.with(">$failed", ">\n$failed") }),
                "a condition with a line end after it" to (13 to { it.with("$failed}", "$failed}\n") }),
                "a condition with more in it" to (13 to { it.with("== 'failed'}", "== 'failed' || zzz}") }),
                "the condition of a call that is answered later" to (13 to { it.with("== 'failed'", "== 'wait'") }),
                "a condition of another step" to (13 to { it.with("ttr_blocks_outcome", "ttr_count__outcome") }),
                "a condition of what is no step" to (13 to { it.with("ttr_blocks_outcome", "ttr_zzz_outcome") }),
                "a condition at a way that has none" to
                    (
                        10 to {
                            it.with(
                                "$gateIn />",
                                "$gateIn><conditionExpression xsi:type=\"tFormalExpression\">" +
                                    "${'$'}{ttr_blocks_outcome == 'end'}</conditionExpression></sequenceFlow>",
                            )
                        }
                    ),
                "a way without its condition" to
                    (12 to { it.without("<conditionExpression .*?</conditionExpression>") }),
                "a listener of another form" to
                    (21 to { it.with("ttrRuns.end(execution, 'step', 'blocks')", "zzz") }),
                "a listener with another kind of end" to (21 to { it.with("'step', 'blocks'", "'zzz', 'blocks'") }),
                "a listener of another step" to (21 to { it.with("'step', 'blocks'", "'step', 'count_'") }),
                "a listener of what is no step" to (21 to { it.with("'step', 'blocks'", "'step', 'zzz'") }),
                "a normal end where the time is over" to
                    (82 to { it.with("ttrRuns.end(execution, 'deadline', '')", "ttrRuns.done(execution)") }),
                "another duration" to (76 to { it.with("${'$'}{ttr_deadline}", "PT1H") }),
            )
        for ((what, case) in cases) {
            "refused: $what" {
                refused(change = case.second) shouldStartWith
                    "bundle trailing_loop: bpmn/trailing_loop.bpmn, line ${case.first}: "
            }
        }

        "refused: the condition of a branch the step does not have" {
            refused("route_order", { WorkflowBundles.copy() }) {
                it.with("ttr_if_1_branch == 'then'", "ttr_if_1_branch == 'zzz'")
            } shouldContain
                "bpmn/route_order.bpmn, line "
        }

        // ---- the file itself ----

        val inTheFile =
            mapOf<String, (String) -> String>(
                "a comment" to { it.with(begin, "<!-- zzz -->$begin") },
                "a comment behind the last element" to { "$it<!-- zzz -->\n" },
                "a processing instruction" to { it.with(begin, "<?zzz zzz?>$begin") },
                "a marked section" to { it.with("${'$'}{ttr_deadline}", "<![CDATA[${'$'}{ttr_deadline}]]>") },
                "a namespace that nothing uses" to { it.with("<definitions ", "<definitions xmlns:z=\"urn:zzz\" ") },
                "a namespace under another prefix" to
                    { it.replace("camunda:", "c:").replace("xmlns:camunda", "xmlns:c") },
            )
        for ((what, change) in inTheFile) {
            "refused: $what" {
                refused(change = change) shouldStartWith "bundle trailing_loop: bpmn/trailing_loop.bpmn, line "
            }
        }

        val atItsBegin =
            mapOf<String, (String) -> String>(
                "a file without its first line" to { it.substringAfter('\n') },
                "a first line of another encoding" to { it.with("UTF-8", "ISO-8859-1") },
                "a first line of another version" to { it.with("version=\"1.0\"", "version=\"1.1\"") },
                "a mark before the first line" to { Char(0xFEFF) + it },
            )
        for ((what, change) in atItsBegin) {
            "refused: $what" {
                refused(change = change) shouldBe
                    "bundle trailing_loop: bpmn/trailing_loop.bpmn does not begin as the compiler begins it"
            }
        }

        "refused: a file that is not UTF-8" {
            val dir = WorkflowBundles.compiled()
            val file = dir.resolve(bpmn(loop))
            val before = Fingerprints.sha256(file.readBytes())
            file.writeBytes(file.readBytes() + byteArrayOf(0xC3.toByte(), 0x28))
            dir.resolve(manifest(loop)).let {
                it.writeText(it.readText().replace(before, Fingerprints.sha256(file.readBytes())))
            }
            findings(dir) shouldBe listOf("bundle trailing_loop: bpmn/trailing_loop.bpmn is not UTF-8")
        }

        "refused as before: a document type, and an entity from outside" {
            for (type in listOf(
                "<!DOCTYPE definitions>",
                "<!DOCTYPE definitions [<!ENTITY zzz SYSTEM \"file:///zzz\">]>",
            )) {
                refused { it.with("?>\n", "?>\n$type\n") } shouldBe
                    "bundle trailing_loop: bpmn/trailing_loop.bpmn is not BPMN"
            }
        }

        // ---- the names ----

        fun renamed(name: String): Path {
            val dir = WorkflowBundles.compiled()
            dir.resolve(manifest(loop)).let {
                it.writeText(it.readText().with("\"name\": \"b_\"", "\"name\": \"$name\""))
            }
            dir.rewrite(loop) { text ->
                text.replace("\"b_", "\"$name").replace("'b_'", "'$name'").replace("ttr_b_", "ttr_$name")
            }
            return dir
        }

        val noNames =
            listOf("b'x", "b x", "b.x", "1b", "b__x", "b".repeat(65), "b${'$'}", "request", "ttr", "ttr_b") +
                listOf("ttr_steps", "ttr_return_1", "ttr_return_9", "ttr_fail_9", "ttr_end") +
                // Letters of the language that no id in XML holds.
                listOf("a×b", "a÷b", "ŉ", "aſ", "Ǆ", "bș")

        "refused: a step whose name is none, though the file has it too" {
            for (name in noNames) {
                findings(renamed(name)) shouldBe
                    listOf("bundle trailing_loop: a step has a name that no step can have")
            }
        }

        "refused: a file that has the key with zeros for its digits" {
            val dir = renamed("wf_trailing_loop_000000000000")
            val said = "has the workflow's key with zeros for its digits"
            findings(dir) shouldBe listOf("bundle trailing_loop: bpmn/trailing_loop.bpmn $said")
            WorkflowFileCheck.problem(dir.resolve(bpmn(loop)).readText(), "file") shouldBe "file $said"
        }

        "a name may have letters beyond ASCII, as the language allows" {
            WorkflowBundles.load(renamed("žádost")).warnings.shouldBeEmpty()
        }

        "refused: a branch whose name is none, though the file has it too" {
            val dir = WorkflowBundles.copy()
            dir.resolve(manifest("route_order")).let {
                it.writeText(it.readText().with("\"branch\": \"then\"", "\"branch\": \"the'n\""))
            }
            dir.rewrite(
                "route_order",
            ) { it.replace("'then'", "'the'n'").replace("gate_branch_then", "gate_branch_the'n") }
            findings(dir) shouldBe listOf("bundle route_order: a step has a branch with a name that no branch can have")
        }

        "refused: an end whose id is none, though the file has it too" {
            val dir = WorkflowBundles.compiled()
            dir.resolve(manifest(loop)).let { it.writeText(it.readText().with("\"ttr_return_1\"", "\"ttr_zzz\"")) }
            dir.rewrite(loop) { it.replace("ttr_return_1", "ttr_zzz") }
            findings(dir) shouldBe listOf("bundle trailing_loop: an end has an id that no end can have")
        }

        "the service's own processes have the forms of a workflow" {
            for (own in listOf(SingleRecipe.workflow(null), DirectProcess.workflow(null))) {
                (own.processKey in WorkflowFileCheck.OWN_PROCESSES) shouldBe true
                WorkflowFileCheck.problem(own.bpmn, "own.bpmn") shouldBe null
            }
        }

        // ---- a file without its manifest, as the engine has it ----

        fun written(name: String = loop) = WorkflowBundles.compiled().resolve(bpmn(name)).readText()

        fun String.keyed(of: String = key) = replace(of, WorkflowBundles.keyOf(of, this))

        "every file of the bundles is taken without its manifest" {
            for (dir in listOf(WorkflowBundles.compiled(), WorkflowBundles.compiledNow(), WorkflowBundles.copy())) {
                val pieces = WorkflowBundles.load(dir).pieces
                for (piece in pieces.values.filter { it.bpmn != null }) {
                    WorkflowFileCheck.problem(piece.bpmn!!, piece.name) shouldBe null
                }
            }
        }

        for ((what, case) in cases) {
            "refused without its manifest: $what" {
                val found = WorkflowFileCheck.problem(case.second(written()).keyed(), "file")
                found.orEmpty() shouldStartWith "file, line "
                found.orEmpty() shouldNotContain "zzz"
            }
        }

        "refused without its manifest: digits that are not the file's, a key of another form, a document type" {
            WorkflowFileCheck.problem(another(written()), "file") shouldBe
                "the key of file does not belong to what is in it"
            for (other in listOf("wf_trailing_loop", "zzz", "wf_a b_c4498910ac36", "wf_${key.takeLast(12)}")) {
                WorkflowFileCheck.problem(written().replace(key, other), "file") shouldBe
                    "the key of file is not one of a workflow"
            }
            WorkflowFileCheck.problem(written().with("?>\n", "?>\n<!DOCTYPE definitions>\n"), "file") shouldBe
                "file is not BPMN"
            WorkflowFileCheck.problem("zzz", "file") shouldBe "file does not begin as the compiler begins it"
        }

        "refused without its manifest: a step whose name is none" {
            val file = written().replace("\"b_", "\"b x").replace("'b_'", "'b x'").replace("ttr_b_", "ttr_b x")
            WorkflowFileCheck.problem(file.keyed(), "file") shouldBe "a step has a name that no step can have"
        }

        "refused without its manifest: a second whole process, with steps of its own" {
            val file = written("answer_only")
            val own = Regex("wf_answer_only_[0-9a-f]{12}").find(file)!!.value
            val more = written("format_release")
            val second = more.substring(more.indexOf("  <process "), more.indexOf("</definitions>"))
            val other = file.with("</definitions>", "$second</definitions>")
            WorkflowFileCheck.problem(file, "file") shouldBe null
            WorkflowFileCheck.problem(more, "file") shouldBe null
            WorkflowFileCheck.problem(other.keyed(own), "file").orEmpty() shouldStartWith
                "file, line ${file.lines().indexOf("</definitions>") + 1}: "
        }

        "a file is taken with its manifest and without it, or it is refused with it and without it" {
            fun same(
                what: String,
                dir: Path,
                taken: Boolean,
            ) = withClue(what) {
                WorkflowFileCheck.problem(dir.resolve(bpmn(loop)).readText(), "file").isNullOrEmpty() shouldBe taken
                runCatching { WorkflowBundles.load(dir) }.isSuccess shouldBe taken
            }
            same("the file as it is", WorkflowBundles.compiled(), taken = true)
            same(
                "another file under its own key",
                WorkflowBundles.compiled().apply { rewrite(loop, another) },
                taken = true,
            )
            same(
                "another file under the old key",
                WorkflowBundles.compiled().apply { editBpmn(loop, another) },
                taken = false,
            )
            for ((what, case) in cases) {
                same(what, WorkflowBundles.compiled().apply { rewrite(loop, case.second) }, taken = false)
            }
            for ((what, change) in inTheFile + atItsBegin) {
                same(what, WorkflowBundles.compiled().apply { rewrite(loop, change) }, taken = false)
            }
            for (name in noNames + "wf_trailing_loop_000000000000") same(name, renamed(name), taken = false)
            for (name in listOf(
                "žádost",
                "b".repeat(64),
                "requested",
                "tt",
                "_b",
                "if_9",
            )) {
                same(name, renamed(name), taken = true)
            }
        }

        "a key of another form is refused with the manifest and without it, though its digits are the file's" {
            for (bare in listOf(
                "",
                "wf_",
                "wf__",
                "trailing_loop_",
                "WF_trailing_loop_",
                "wf_trailing_loop",
                "wf_1_",
            )) {
                val dir = WorkflowBundles.compiled()
                val file = written().replace(key, bare + "0".repeat(12))
                val own = WorkflowBundles.keyOf(bare + "0".repeat(12), file)
                dir.editBpmn(loop) { written().replace(key, own) }
                dir.resolve(manifest(loop)).let { it.writeText(it.readText().replace(key, own)) }
                withClue(own) {
                    WorkflowFileCheck.problem(written().replace(key, own), "file") shouldBe
                        "the key of file is not one of a workflow"
                    findings(dir) shouldBe
                        listOf("bundle trailing_loop: the key of its process is not one of the workflow trailing_loop")
                }
            }
        }

        /** The bundles with the workflow answer_only as [name], under the key that belongs to its file; the file as well. */
        fun answerAs(name: String): Pair<Path, String> {
            val dir = WorkflowBundles.compiled()
            dir.resolve("automation/answer_only").moveTo(dir.resolve("automation/$name"))
            val bundle = dir.resolve("automation/$name/$name.bundle")
            dir.resolve("automation/$name/answer_only.bundle").moveTo(bundle)
            val process = bundle.resolve("bpmn/answer_only.bpmn")
            val before = process.readText()
            val key = Regex("wf_answer_only_[0-9a-f]{12}").find(before)!!.value
            val named = "wf_${name}_${key.takeLast(12)}"
            val after = before.replace(key, named).let { it.replace(named, WorkflowBundles.keyOf(named, it)) }
            process.writeText(after)
            bundle.resolve("manifest.json").let {
                it.writeText(
                    it
                        .readText()
                        .with("\"name\": \"answer_only\"", "\"name\": \"$name\"")
                        .replace(key, WorkflowBundles.keyOf(named, before.replace(key, named)))
                        .replace(Fingerprints.sha256(before), Fingerprints.sha256(after)),
                )
            }
            // It runs the workflow by its old name.
            dir.resolve("automation/ask_first").toFile().deleteRecursively()
            return dir to after
        }

        "refused: a workflow whose name is none, though its key has it too" {
            findings(answerAs("answer only").first) shouldBe
                listOf("bundle answer only: the key of its process is not one of the workflow answer only")
        }

        "refused, with the manifest and without it: a workflow's key of a reserved form" {
            for (name in listOf("a_0123456789ab__b", "a_0123456789ab_", "a_0123456789ab___", "a__0123456789ab__b_c")) {
                val (dir, text) = answerAs(name)
                withClue(name) {
                    WorkflowFileCheck.problem(text, "file") shouldBe "the key of file is not one of a workflow"
                    findings(dir) shouldBe
                        listOf("bundle $name: the key of its process is not one of the workflow $name")
                }
            }
        }

        "a workflow's key of no reserved form is taken" {
            for (name in listOf(
                "a__b",
                "a_0123456789ab",
                "a_0123456789ab_b",
                "a_0123456789a__b",
                "a_0123456789ag__b",
                "a_",
            )) {
                val (dir, text) = answerAs(name)
                withClue(name) {
                    WorkflowFileCheck.problem(text, "file") shouldBe null
                    WorkflowBundles.load(dir).pieces.containsKey(name) shouldBe true
                }
            }
        }

        // ---- every way a bundle is loaded ----

        fun changed() = WorkflowBundles.compiled().apply { rewrite(loop) { it.with("== 'failed'", "== 'zzz'") } }
        val finding = "bundle trailing_loop: bpmn/trailing_loop.bpmn, line 13: "

        "a preview with such a file is refused at its refresh" {
            val head = "a".repeat(40)
            val bundles =
                Bundles(
                    "master",
                    PreviewsConfig(listOf("model/maya/*"), 24),
                    { WorkflowBundles.checkout(WorkflowBundles.compiled()) },
                    WorkflowBundles.loader(),
                    MemoryBook(),
                    previewAuthority = { _, ref, _ ->
                        ChangePreviewProof("00000000-0000-0000-0000-000000000001", "17", ref, head, 1)
                    },
                    previewSource = { branch, commit, load ->
                        load(WorkflowBundles.checkout(changed()).copy(branch = branch, commit = commit))
                    },
                    refreshRoles = setOf("ops"),
                )
            val maya =
                Caller("sub-maya", "maya", setOf("ops"), TokenKind.PERSON, "unused", issuer = "https://realm.test")
            val e = shouldThrow<AutomationException> { runBlocking { bundles.refresh("model/maya/1", maya) } }
            e.code shouldBe ErrorCode.BUNDLE_INVALID
            "${e.detail}" shouldContain finding
            bundles.previews().shouldBeEmpty()
        }

        "a stored bundle with such a file is not served by another replica, and no run gets it" {
            val book = MemoryBook()

            fun replica() =
                Bundles(
                    "master",
                    PreviewsConfig(emptyList(), 24),
                    { WorkflowBundles.checkout(WorkflowBundles.compiled()) },
                    WorkflowBundles.loader(),
                    book,
                )
            val id = runBlocking { replica().refresh() }.bundle.id
            book.files[id] = BundleFiles.read(changed(), emptySet())
            val other = replica()
            runBlocking { other.follow() }
            other.served shouldBe null
            shouldThrow<BundleInvalidException> {
                runBlocking {
                    other.bundle(
                        id,
                    )
                }
            }.diagnostics.single() shouldStartWith
                finding
        }
    })
