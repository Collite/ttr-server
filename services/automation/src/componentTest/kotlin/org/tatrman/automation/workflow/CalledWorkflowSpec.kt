// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val FETCH = "wf_demo_orders_fetch_000000000000"
private val CALLED_1 = fetch("read_a", "write_y")
private val CALLED_2 = fetch("read_a", "read_b", "write_y")

/** The key of the workflow of these steps: its digits are those of its file. */
private fun fetch(vararg steps: String) = StandIns(steps.associateWith { read() }, key = FETCH).workflow.processKey

/** A step that runs another workflow. Which process that is, the service answers for each run. */
class CalledWorkflowSpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<String>()
        val pinned = ConcurrentHashMap<UUID, String>()
        beforeEach {
            calls.clear()
            pinned.clear()
        }

        fun counted(answer: (StepCall) -> StepAnswer = { StepAnswer.Done() }) =
            write {
                calls += "${it.run} ${it.path}"
                answer(it)
            }

        fun caller(deadline: Duration) =
            StandIns(
                linkedMapOf("read_type" to read(), "fetch" to StandIns.DO, "release" to counted()),
                deadline,
            )

        /** One caller and two versions of the workflow it calls; [write] is the write of both. */
        fun served(
            deadline: Duration = Duration.ofMinutes(5),
            write: Step = counted(),
        ) = Served(
            caller(deadline),
            StandIns(linkedMapOf("read_a" to read(), "write_y" to write), name = "demo.orders.fetch", key = FETCH),
            StandIns(
                linkedMapOf("read_a" to read(), "read_b" to read(), "write_y" to write),
                name = "demo.orders.fetch",
                key = FETCH,
            ),
            called = { pinned[it] },
        )

        val journals =
            mapOf(
                CALLED_1 to listOf("read_type", "fetch", "fetch/read_a", "fetch/write_y", "release"),
                CALLED_2 to listOf("read_type", "fetch", "fetch/read_a", "fetch/read_b", "fetch/write_y", "release"),
            )

        fun WorkflowRig.steps(run: UUID) = journal(run).map { it.substringBefore(' ') }

        "two runs of one caller each run their own version of the called workflow, and its steps are the run's own" {
            val served = served()
            served.all().first().bpmn.let { caller ->
                caller shouldNotContain CALLED_1
                caller shouldNotContain CALLED_2
            }
            rig(served, start = false) {
                served.all().forEach(it.engine::deploy)
                listOf(CALLED_1, CALLED_2).forEach { key -> pinned[it.request(key)] = key }
                it.engine.start()
                pinned.forEach { (run, key) ->
                    val result = it.sealed(run)
                    result.text("status") shouldBe "done"
                    it.steps(run) shouldContainExactly journals.getValue(key)
                    result.getValue("effects").jsonArray.map { e -> e.jsonObject.text("step") } shouldContainExactly
                        listOf("fetch/write_y", "release")
                }
                it.engineIsEmpty()
            }
        }

        "on two replicas every run calls its own version, and every write is sent once" {
            // There are more runs than one replica has room for, and no write ends before the other one works too.
            val both = CountDownLatch(1)
            val held =
                counted {
                    both.await(20, TimeUnit.SECONDS)
                    StepAnswer.Done()
                }
            val served = served(write = held)
            replicas(served, start = false) { a, b ->
                served.all().forEach(a.engine::deploy)
                repeat(20) { i -> pinned[a.request("r$i")] = if (i % 2 == 0) CALLED_1 else CALLED_2 }
                a.engine.start()
                b.engine.start()
                val working = { a.rows("SELECT DISTINCT replica FROM automation.effects") { it.getString(1) } }
                await("both replicas work") { working().takeIf { it.size == 2 } }
                both.countDown()
                pinned.forEach { (run, key) ->
                    a.sealed(run).text("status") shouldBe "done"
                    a.steps(run) shouldContainExactly journals.getValue(key)
                }
                calls shouldHaveSize 40
                calls.toSet() shouldHaveSize 40
                a.engineIsEmpty()
            }
        }

        "the called process gets the rest of the run's time and a minute more, so that only the run's timer fires" {
            val gate = CountDownLatch(1)
            val slow =
                counted {
                    gate.await()
                    StepAnswer.Done()
                }
            val served = served(Duration.ofSeconds(6), slow)
            rig(served, start = false) {
                try {
                    served.all().forEach(it.engine::deploy)
                    val run = it.request("r")
                    pinned[run] = CALLED_1
                    it.engine.start()
                    await("the called write is in flight") { calls.firstOrNull() }
                    val given =
                        it.rows("SELECT text_ FROM engine.act_ru_variable WHERE name_ = 'ttr_deadline'") { r ->
                            Duration.parse(r.getString(1)).seconds
                        }
                    given shouldHaveSize 2
                    given.min() shouldBe 6
                    given.max() shouldBeInRange 60L..66L
                    val result = it.sealed(run)
                    result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                    val effect =
                        result
                            .getValue("effects")
                            .jsonArray
                            .single()
                            .jsonObject
                    effect.text("step") shouldBe "fetch/write_y"
                    effect.text("why") shouldBe "deadline"
                    gate.countDown()
                    it.engineIsEmpty()
                    it.result(run) shouldBe result
                    calls shouldContainExactly listOf("$run fetch/write_y")
                } finally {
                    gate.countDown()
                }
            }
        }

        "a step that fails in the called process ends the run, and the caller's next step is not performed" {
            val served = served(write = counted { StepAnswer.Failed("no such order", FailureCode.OWN) })
            rig(served, start = false) {
                served.all().forEach(it.engine::deploy)
                val run = it.request("r")
                pinned[run] = CALLED_1
                it.engine.start()
                val failure = it.sealed(run).getValue("failure").jsonObject
                failure.text("step") shouldBe "fetch/write_y"
                failure.text("kind") shouldBe "step"
                failure.text("message") shouldBe "no such order"
                it.engineIsEmpty()
                calls shouldContainExactly listOf("$run fetch/write_y")
            }
        }

        "what a called workflow ends with, without a failure and without a value, the caller ends with too" {
            // As a write that waits for somebody's approval: the ledger has the step's end, and the engine is told so.
            val waits =
                counted {
                    LedgerTestDb.ready().getDataSource().readCommitted { c ->
                        c.exec(
                            "UPDATE automation.effects SET state = 'needs_approval', outcome = 'end', " +
                                "effect = 'needs_approval' WHERE run_id = ? AND step_path = ?",
                            it.run,
                            it.path,
                        )
                    }
                    StepAnswer.Settled("end")
                }
            val served = served(write = waits)
            rig(served, start = false) {
                served.all().forEach(it.engine::deploy)
                val run = it.request("r")
                pinned[run] = CALLED_1
                it.engine.start()
                val result = it.sealed(run)
                result.text("status") shouldBe "done"
                it.steps(run) shouldContainExactly journals.getValue(CALLED_1).dropLast(1)
                it.journal(run)[1] shouldBe "fetch finished end - 1"
                it.engineIsEmpty()
            }
        }
    })
