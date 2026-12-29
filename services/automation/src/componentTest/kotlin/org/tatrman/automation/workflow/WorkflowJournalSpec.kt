// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.Entry
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.ledger.Ledger
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** What the journal decides at each entry of a step, and what a run is sealed with. */
class WorkflowJournalSpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<String>()
        beforeEach { calls.clear() }

        fun counted(step: Step) =
            Step(step.kind, step.write, step.retryable, step.operation) {
                calls += "${it.path} ${it.attempt}"
                step.perform(it)
            }

        /** The row an earlier entry left: the engine lost its transaction after the journal's had committed. */
        fun WorkflowRig.enteredBefore(
            run: UUID,
            state: String,
            outcome: String? = null,
            write: Boolean = true,
        ) = execute(
            "INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, outcome, replica) " +
                "VALUES (?, 'a', 'x', ?, false, ?, ?, 'gone')",
            run,
            write,
            state,
            outcome,
        )

        fun WorkflowRig.sections(run: UUID) =
            rows("SELECT section FROM automation.run_protocol WHERE run = ? ORDER BY at, seq, section", run) {
                it.getString(1)
            }

        fun failure(result: JsonObject) = result.getValue("failure").jsonObject

        "no row: started is committed before the step runs, and its answer finishes the row" {
            lateinit var rig: WorkflowRig
            val during = CopyOnWriteArrayList<String>()
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            counted(
                                write {
                                    during += rig.journal(it.run)
                                    StepAnswer.Done(JsonObject(mapOf("rows" to JsonPrimitive(3))))
                                },
                            ),
                    ),
                )
            rig(steps) {
                rig = it
                val run = it.request("r")
                it.sealed(run).text("status") shouldBe "done"
                during shouldContainExactly listOf("a started - 1")
                it.journal(run) shouldContainExactly listOf("a finished ok done_confirmed 1")
                it.rows("SELECT output ->> 'rows' FROM automation.effects") { r -> r.getString(1) } shouldBe listOf("3")
            }
        }

        "a finished row: the step keeps its answer and is not performed" {
            rig(StandIns(linkedMapOf("a" to counted(write()), "b" to counted(read()))), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                it.enteredBefore(run, "finished", "ok")
                it.engine.start()
                it.sealed(run).text("status") shouldBe "done"
                calls shouldContainExactly listOf("b 1")
            }
        }

        "a step is over when it has its end, or its run has one or has to end, and nothing is written for that" {
            rig(StandIns(mapOf("a" to read())), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val journal = Journal(it.db, "replica-0", it.pause)
                val new = it.request("new")
                val begun = it.request("begun").also { run -> it.enteredBefore(run, "started", write = false) }
                val finished =
                    it.request("finished").also { run ->
                        it.enteredBefore(run, "finished", "ok", write = false)
                    }
                val cancelled = it.request("cancelled").also { run -> it.cancel(run) }
                val late = it.request("late").also { run -> it.due(run) }
                val sealed = it.request("sealed")
                it.execute("UPDATE automation.runs SET sealed_at = now(), result = '{}' WHERE id = ?", sealed)
                val runs = listOf(new, begun, finished, cancelled, late, sealed)
                runs.map { run -> journal.isOver(run, "a") } shouldBe listOf(false, false, true, true, true, true)
                // The end of one step is not that of another.
                journal.isOver(finished, "b") shouldBe false
                it.journal(new).shouldBeEmpty()
            }
        }

        "a started row of a retryable step: performed again, counted as a further attempt" {
            rig(StandIns(mapOf("a" to counted(write(retryable = true)))), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                it.enteredBefore(run, "started")
                it.engine.start()
                it.sealed(run).text("status") shouldBe "done"
                calls shouldContainExactly listOf("a 2")
                it.journal(run) shouldContainExactly listOf("a finished ok done_confirmed 2")
            }
        }

        "a started row of any other write: nothing is sent, the effect is not confirmed, the run goes on" {
            rig(StandIns(linkedMapOf("a" to counted(write()), "b" to counted(read()))), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                it.enteredBefore(run, "started")
                it.engine.start()
                val result = it.sealed(run)
                result.text("status") shouldBe "done"
                val effect =
                    result
                        .getValue("effects")
                        .jsonArray
                        .single()
                        .jsonObject
                effect.text("effect") shouldBe "done_not_confirmed"
                effect.text("why") shouldBe "restart"
                calls shouldContainExactly listOf("b 1")
            }
        }

        "a finish that waited for the run's row reads what was committed meanwhile" {
            // The service's pool is REPEATABLE READ, where this finish would fail with 40001.
            val entered = CountDownLatch(1)
            val go = CountDownLatch(1)
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            write {
                                entered.countDown()
                                go.await()
                                StepAnswer.Done()
                            },
                    ),
                )
            rig(steps) {
                val run = it.request("r")
                entered.await()
                it.db.connection.use { c ->
                    c.createStatement().use { s ->
                        s.execute("UPDATE automation.runs SET origin = 'x' WHERE id = '$run'")
                    }
                    go.countDown()
                    Thread.sleep(1000)
                    c.commit()
                }
                it.sealed(run).text("status") shouldBe "done"
                it.journal(run) shouldContainExactly listOf("a finished ok done_confirmed 1")
            }
        }

        "a step entered after the deadline is not performed: the run fails by its deadline" {
            lateinit var rig: WorkflowRig
            val steps =
                StandIns(
                    linkedMapOf(
                        "a" to
                            counted(
                                read {
                                    rig.expire(it.run)
                                    StepAnswer.Done()
                                },
                            ),
                        "b" to counted(write()),
                    ),
                )
            rig(steps) {
                rig = it
                val run = it.request("r")
                val result = it.sealed(run)
                result.text("status") shouldBe "failed"
                failure(result).text("kind") shouldBe "deadline"
                failure(result).text("step") shouldBe "b"
                result.getValue("effects").jsonArray.shouldBeEmpty()
                calls shouldContainExactly listOf("a 1")
                it.journal(run).last() shouldBe "b held failed - 1"
            }
        }

        "after the deadline a write that may already have been sent is not sent again" {
            rig(StandIns(mapOf("a" to counted(write(retryable = true)))), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                it.enteredBefore(run, "started")
                it.expire(run)
                it.engine.start()
                val result = it.sealed(run)
                failure(result).text("kind") shouldBe "deadline"
                result
                    .getValue("effects")
                    .jsonArray
                    .single()
                    .jsonObject
                    .text("why") shouldBe "restart"
                calls.shouldBeEmpty()
            }
        }

        "a run that reaches its normal end after its deadline is failed, with its effects as they are" {
            lateinit var rig: WorkflowRig
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            write {
                                rig.expire(it.run)
                                StepAnswer.Done()
                            },
                    ),
                )
            rig(steps) {
                rig = it
                val result = it.sealed(it.request("r"))
                result.text("status") shouldBe "failed"
                failure(result).text("kind") shouldBe "deadline"
                result
                    .getValue("effects")
                    .jsonArray
                    .single()
                    .jsonObject
                    .text("effect") shouldBe "done_confirmed"
            }
        }

        "an exception is recorded, the step comes back when its lock lapses, and the run passes" {
            rig(
                StandIns(
                    mapOf(
                        "a" to
                            counted(
                                read {
                                    if (it.attempt ==
                                        1
                                    ) {
                                        error("the pool is closed")
                                    } else {
                                        StepAnswer.Done()
                                    }
                                },
                            ),
                    ),
                ),
            ) {
                val run = it.request("r")
                await("the exception is recorded") {
                    it
                        .rows(
                            "SELECT error FROM automation.effects WHERE error IS NOT NULL",
                        ) { r -> r.getString(1) }
                        .firstOrNull()
                } shouldBe "the pool is closed"
                it.sealed(run, Duration.ofSeconds(60)).text("status") shouldBe "done"
                calls shouldContainExactly listOf("a 1", "a 2")
                it.rows("SELECT error FROM automation.effects") { r -> r.getString(1) } shouldBe listOf(null)
            }
        }

        "a step that keeps failing until the deadline is named with the code of its last error" {
            val steps = StandIns(mapOf("a" to read { error("the pool is closed") }), Duration.ofSeconds(3))
            rig(steps) {
                val failure = failure(it.sealed(it.request("r")))
                failure.text("kind") shouldBe "deadline"
                failure.text("step") shouldBe "a"
                failure.text("message") shouldBe "the run's deadline passed; step a kept failing: step-broken"
            }
        }

        "a failed step ends the run failed and is named; the protocol has the request, each step and the result" {
            rig(
                StandIns(
                    linkedMapOf(
                        "a" to read(),
                        "b" to read { StepAnswer.Failed("no such order", FailureCode.OWN) },
                        "c" to counted(write()),
                    ),
                ),
            ) {
                val run = it.request("r")
                val result = it.sealed(run)
                result.text("status") shouldBe "failed"
                failure(result) shouldBe
                    JsonObject(
                        mapOf(
                            "step" to JsonPrimitive("b"),
                            "kind" to JsonPrimitive("step"),
                            "message" to JsonPrimitive("no such order"),
                        ),
                    )
                result.containsKey("returned") shouldBe false
                calls.shouldBeEmpty()
                it.rows(
                    "SELECT concat_ws(' ', section, seq, payload ->> 'step') FROM automation.run_protocol " +
                        "ORDER BY at, seq, section",
                ) { r -> r.getString(1) } shouldContainExactly
                    listOf("request 1", "admission 1", "pins 1", "step 1 a", "step 2 b", "result 1")
            }
        }

        "the first end wins: the deadline seals a run with a write in flight, and its late answer changes nothing" {
            val go = CountDownLatch(1)
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            write {
                                go.await()
                                StepAnswer.Done()
                            },
                    ),
                    Duration.ofSeconds(2),
                )
            rig(steps) {
                val run = it.request("r")
                val result = it.sealed(run)
                failure(result).text("kind") shouldBe "deadline"
                failure(result)["step"] shouldBe JsonNull
                result
                    .getValue("effects")
                    .jsonArray
                    .single()
                    .jsonObject
                    .text("why") shouldBe "deadline"
                go.countDown()
                await("the engine has let the run go") {
                    it.rows("SELECT count(*) FROM engine.act_ru_execution") { r -> r.getInt(1) }.single().takeIf { n ->
                        n ==
                            0
                    }
                }
                it.result(run) shouldBe result
                it.journal(run) shouldContainExactly listOf("a not_confirmed done_not_confirmed 1")
                // An end the engine enters again, or the other end of the same run.
                Sealing(it.db).seal(run, null, null)
                it.result(run) shouldBe result
            }
        }

        "an answer that comes after the run was sealed leaves no trace: a read in flight stays as it was" {
            val go = CountDownLatch(1)
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            read {
                                go.await()
                                StepAnswer.Done(JsonObject(mapOf("rows" to JsonPrimitive(3))))
                            },
                    ),
                    Duration.ofSeconds(2),
                )
            rig(steps) {
                try {
                    val run = it.request("r")
                    val result = it.sealed(run)
                    go.countDown()
                    it.engineIsEmpty()
                    it.result(run) shouldBe result
                    it.journal(run) shouldContainExactly listOf("a started - 1")
                    it.sections(run) shouldContainExactly listOf("request", "admission", "pins", "result")
                } finally {
                    go.countDown()
                }
            }
        }

        "a second answer for a finished step changes nothing" {
            rig(StandIns(mapOf("a" to read())), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                val step = read()
                val journal = Journal(it.db, "replica-0", it.pause)
                journal.enter(run, "a", step, "instance") shouldBe Entry.Perform(1)
                journal.enter(run, "a", step, "instance") shouldBe Entry.Perform(2)
                journal.finish(run, "a", step, 2, StepAnswer.Done(JsonObject(mapOf("rows" to JsonPrimitive(3)))))
                journal.finish(run, "a", step, 1, StepAnswer.Failed("no such order", FailureCode.OWN))
                it.journal(run) shouldContainExactly listOf("a finished ok - 2")
                it.rows("SELECT output ->> 'rows' FROM automation.effects") { r -> r.getString(1) } shouldBe listOf("3")
                it.sections(run) shouldContainExactly listOf("request", "admission", "pins", "step")
            }
        }

        "a step entered after the run was sealed is not performed" {
            rig(StandIns(mapOf("a" to counted(write()))), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val run = it.request("r")
                Sealing(it.db).seal(run, "deadline", null)
                val result = it.result(run)
                it.engine.start()
                it.engineIsEmpty()
                calls.shouldBeEmpty()
                it.journal(run).shouldBeEmpty()
                it.result(run) shouldBe result
            }
        }

        "the engine holds no variable but the deadline and the steps' outcomes" {
            val seen = CopyOnWriteArrayList<String>()
            lateinit var rig: WorkflowRig
            val look: (StepCall) -> StepAnswer = {
                seen += rig.rows("SELECT name_ FROM engine.act_ru_variable") { r -> r.getString(1) }
                StepAnswer.Done(JsonObject(mapOf("customer" to JsonPrimitive("a name"))))
            }
            rig(StandIns(linkedMapOf("a" to read(look), "b" to write(perform = look), "c" to read(look)))) {
                rig = it
                it.sealed(it.request("r"))
                seen.toSet() shouldBe setOf("ttr_deadline", "ttr_a_outcome", "ttr_b_outcome")
            }
        }

        "the sweep of abandoned recipe runs leaves a workflow run alone" {
            val go = CountDownLatch(1)
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            read {
                                go.await()
                                StepAnswer.Done()
                            },
                    ),
                )
            rig(steps) {
                val run = it.request("r")
                it.execute("UPDATE automation.runs SET started_at = started_at - interval '1 day' WHERE id = ?", run)
                Ledger(Duration.ofMinutes(30)).abandonExpiredRuns().shouldBeEmpty()
                go.countDown()
                it.sealed(run).text("status") shouldBeIn listOf("done")
            }
        }
    })
