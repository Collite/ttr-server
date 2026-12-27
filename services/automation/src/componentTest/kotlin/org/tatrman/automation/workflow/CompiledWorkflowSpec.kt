// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.bundle.WorkflowBundles
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** What the compiler makes runs as it is, with stand-ins for the performers. */
class CompiledWorkflowSpec :
    StringSpec({
        lateinit var dir: Path
        beforeEach {
            WorkflowRig.reset()
            dir = WorkflowBundles.compiled()
        }
        afterEach { dir.toFile().deleteRecursively() }

        fun served(performers: Performers = BundleReplica.answering()) =
            BundleReplica("r0", { WorkflowBundles.checkout(dir) }, performers).apply { refresh() }

        /** Of a workflow whose request is an outcome and a message. */
        fun BundleReplica.texts(workflow: String): UUID {
            val key = JsonObject(mapOf("outcome" to JsonPrimitive("a"), "message" to JsonPrimitive("b")))
            return rig.runs.request(WorkflowRig.CALLER, RunRequest(workflow, key = key, requestId = "one").body()).id
        }

        "a compiled workflow runs to a sealed result on two replicas" {
            served().use { a ->
                BundleReplica("r1").use { b ->
                    b.bundles.follow()
                    a.rig.engine.start()
                    b.rig.engine.start()
                    val runs =
                        (1..4).flatMap { n ->
                            listOf(a, b).map { it.rig.request("r$n-${it.name}", workflow = "format_release") }
                        }
                    for (run in runs) {
                        val result = a.rig.sealed(run)
                        result.text("status") shouldBe "done"
                        result.getValue("failure") shouldBe JsonNull
                        b.steps(run).map { it.substringBefore(' ') } shouldContainExactly listOf("outcome", "message")
                        b.pinned(run) shouldBe a.bundles.served?.id
                    }
                    a.rig.engineIsEmpty()
                }
            }
        }

        "steps whose names end with an underscore are found" {
            served().use { a ->
                a.rig.engine.start()
                val run = a.rig.request("one", workflow = "trailing_names")
                a.rig.sealed(run).text("status") shouldBe "done"
                a.steps(run).map { it.substringBefore(' ') } shouldContainExactly listOf("a_", "b_")
            }
        }

        "the deadline passes while the last step works: that end stays, whatever the step answers" {
            val working = CountDownLatch(1)
            val gate = CountDownLatch(1)
            val held =
                BundleReplica.answering {
                    if (it.path == "message") {
                        working.countDown()
                        gate.await()
                    }
                }
            served(held).use { a ->
                a.rig.engine.start()
                val run = a.rig.request("late", workflow = "format_release")
                working.await()
                a.rig.due(run)
                val result = a.rig.sealed(run)
                result.text("status") shouldBe "failed"
                result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                gate.countDown()
                a.rig.engineIsEmpty()
                a.rig.result(run) shouldBe result
            }
        }

        "a workflow without a step is sealed in the transaction that starts it" {
            served().use { a ->
                // No job is there to be executed: nothing but the request ends the run.
                val run = a.texts("answer_only")
                a.rig.result(run)?.text("status") shouldBe "done"
                a.steps(run) shouldBe emptyList()
                a.rig.engineIsEmpty()
                a.texts("answer_only") shouldBe run
            }
        }

        "a workflow may begin with a step that runs another workflow" {
            served().use { a ->
                val run = a.texts("ask_first")
                // The other workflow has run. What it returned is no output of the step yet, so the return finds no value;
                // it is "done" with the two texts once such a step has its output.
                val result = checkNotNull(a.rig.result(run))
                result.text("status") shouldBe "failed"
                result.getValue("failure").jsonObject.run {
                    text("kind") shouldBe "step"
                    text("step") shouldBe "ttr_return_1"
                    text("message") shouldBe "the result requires outcome and message, and there is no value for it"
                }
                a.rig.engineIsEmpty()
            }
        }
    })
