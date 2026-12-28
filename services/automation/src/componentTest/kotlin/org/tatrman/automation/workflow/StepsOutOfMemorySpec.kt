// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** A step in which the memory runs out, with the engine and the journal on PostgreSQL. The error is a stand-in's. */
class StepsOutOfMemorySpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<String>()
        beforeEach { calls.clear() }

        fun step(
            write: Boolean,
            counted: Boolean = false,
            perform: (StepCall) -> Nothing,
        ) = Step(if (write) "call" else "query", write, operation = "demo.orders.release", counted = counted) {
            calls += "${it.path} ${it.attempt}"
            perform(it)
        }

        fun noMemory(): Nothing = throw OutOfMemoryError("Java heap space")

        fun JsonObject.failedOf(step: String) {
            text("status") shouldBe "failed"
            val failure = getValue("failure").jsonObject
            failure.text("step") shouldBe step
            failure.text("kind") shouldBe "step"
            failure.text("message") shouldBe "the service ran out of memory while it performed the step"
        }

        "the step fails at its first entry, the run is sealed by it, and nothing is entered after a restart" {
            val steps =
                StandIns(linkedMapOf("a" to step(write = false) { noMemory() }, "b" to read { error("entered") }))
            rig(steps) {
                val run = it.request("r")
                it.sealed(run).failedOf("a")
                it.journal(run) shouldContainExactly listOf("a failed failed - 1")
                it.protocol(run).single().text("error") shouldBe
                    "the service ran out of memory while it performed the step"
                it.engineIsEmpty()
            }
            WorkflowRig(steps).use {
                it.engine.start()
                // Longer than the engine waits before it tries a job again.
                Thread.sleep(7_000)
                calls shouldContainExactly listOf("a 1")
            }
        }

        "a write that may have run is not confirmed, and the step fails" {
            for (counted in listOf(false, true)) {
                calls.clear()
                val write =
                    step(write = true, counted) {
                        if (counted) it.sends(null).leave(1, SoFar())
                        noMemory()
                    }
                rig(StandIns(mapOf("a" to write))) {
                    val run = it.request("r")
                    val result = it.sealed(run)
                    result.failedOf("a")
                    it.journal(run) shouldContainExactly listOf("a not_confirmed failed done_not_confirmed 1")
                    val effect =
                        result
                            .getValue("effects")
                            .jsonArray
                            .single()
                            .jsonObject
                    effect.text("effect") shouldBe "done_not_confirmed"
                    effect.text("why") shouldBe "no_answer"
                    calls.size shouldBe 1
                }
            }
        }

        "a write that never left has no effect, and the step fails" {
            rig(StandIns(mapOf("a" to step(write = true, counted = true) { noMemory() }))) {
                val run = it.request("r")
                it.sealed(run).failedOf("a")
                it.journal(run) shouldContainExactly listOf("a not_sent failed - 0")
                calls.size shouldBe 1
            }
        }

        "any other error stays the engine's, which enters the step again" {
            rig(StandIns(mapOf("a" to step(write = false) { throw StackOverflowError() }))) {
                val run = it.request("r")
                // Its lock has to run out first.
                await("the step is entered again", Duration.ofSeconds(60)) {
                    calls.size.takeIf { n ->
                        n > 1
                    }
                } shouldBeGreaterThan
                    1
                it.result(run) shouldBe null
                it.rows(
                    "SELECT state, error FROM automation.effects",
                ) { r -> r.getString(1) to r.getString(2) } shouldBe
                    listOf("started" to null)
            }
        }
    })
