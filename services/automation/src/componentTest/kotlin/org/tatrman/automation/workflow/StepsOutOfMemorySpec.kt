// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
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
                val result = it.sealed(run)
                result.failedOf("a")
                it.journal(run) shouldContainExactly listOf("a not_sent failed - 0")
                result.getValue("effects").jsonArray.shouldBeEmpty()
                it.rows("SELECT effect_detail::text FROM automation.effects") { r -> r.getString(1) } shouldBe
                    listOf(null)
                calls.size shouldBe 1
            }
        }

        "a send whose process ended says restart, also when the memory runs out in the next entry" {
            val write =
                Step("call", write = true, retryable = true, operation = "demo.orders.release", counted = true) {
                    noMemory()
                }
            rig(StandIns(mapOf("a" to write)), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                it.execute(
                    "INSERT INTO automation.effects " +
                        "(run_id, step_path, kind, write, retryable, state, attempt, replica) " +
                        "VALUES (?, 'a', 'call', true, true, 'started', 1, 'gone')",
                    run,
                )
                it.engine.start()
                val result = it.sealed(run)
                result.failedOf("a")
                val effect =
                    result
                        .getValue("effects")
                        .jsonArray
                        .single()
                        .jsonObject
                effect.text("effect") shouldBe "done_not_confirmed"
                effect.text("why") shouldBe "restart"
            }
        }

        "a step that already has its end is answered with it; what another entry met is noted beside it" {
            val output = JsonObject(mapOf("branch" to JsonPrimitive("else")))
            for (write in listOf(false, true)) {
                val step = Step("call", write, operation = "demo.orders.release") { StepAnswer.Done(output) }
                rig(StandIns(mapOf("a" to step)), start = false) {
                    it.engine.deploy(it.workflows.all().single())
                    val run = it.request("r")
                    val journal = Journal(it.db, "replica-0", it.pause)
                    journal.enter(run, "a", step, "i") shouldBe Entry.Perform(1)
                    journal.finish(run, "a", step, 1, StepAnswer.Done(output)) shouldBe "ok"
                    val before = it.journal(run)
                    val entries = it.protocol(run).size
                    // It had its answer, so the end is its own.
                    journal.outOfMemory(run, "a", step, 1, 1, 1, came = true) shouldBe Entry.Answered("ok", output)
                    it.protocol(run).size shouldBe entries
                    // It had none: another entry has ended the step.
                    journal.outOfMemory(run, "a", step, 1, 1, 1, came = false) shouldBe Entry.Answered("ok", output)
                    val noted =
                        it.protocol(run).drop(entries).map { entry ->
                            entry.text("what") to entry.text("effect")
                        }
                    noted shouldBe if (write) listOf("other_entry" to "done_not_confirmed") else emptyList()
                    it.journal(run) shouldBe before
                }
            }
        }

        "a run that was sealed meanwhile keeps its result, and what became of the write goes beside it" {
            for (counted in listOf(false, true)) {
                lateinit var rig: WorkflowRig
                val write =
                    step(write = true, counted) {
                        if (counted) it.sends(null).leave(1, SoFar())
                        rig.due(it.run)
                        rig.sealed(it.run)
                        noMemory()
                    }
                rig(StandIns(mapOf("a" to write)), start = false) {
                    rig = it
                    it.engine.start()
                    val run = it.request("r")
                    val result = it.sealed(run)
                    val failure = result.getValue("failure").jsonObject
                    failure.text("kind") shouldBe "deadline"
                    failure.text("message") shouldBe "the run's deadline passed"
                    val late = await("the late answer is recorded") { it.protocol(run, "addendum").singleOrNull() }
                    listOf("what", "step", "state", "effect", "error").map(late::text) shouldBe
                        listOf(
                            "late_answer",
                            "a",
                            "not_confirmed",
                            "done_not_confirmed",
                            "the service ran out of memory while it performed the step",
                        )
                    it.result(run) shouldBe result
                }
            }
        }

        "a run that was cancelled meanwhile ends as cancelled" {
            lateinit var rig: WorkflowRig
            val read =
                step(write = false) {
                    rig.cancel(it.run)
                    noMemory()
                }
            rig(StandIns(mapOf("a" to read)), start = false) {
                rig = it
                it.engine.start()
                val run = it.request("r")
                val failure = it.sealed(run).getValue("failure").jsonObject
                failure.text("kind") shouldBe "cancelled"
                failure.text("message") shouldBe "the run was cancelled"
                it.engineIsEmpty()
            }
        }

        "the engine says that it works, from before its start until after its stop" {
            rig(StandIns(mapOf("a" to read())), start = false) {
                it.engine.working() shouldBe true
                it.engine.start()
                it.engine.working() shouldBe true
                it.sealed(it.request("r")).text("status") shouldBe "done"
                it.engine.drain()
                it.engine.working() shouldBe true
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
