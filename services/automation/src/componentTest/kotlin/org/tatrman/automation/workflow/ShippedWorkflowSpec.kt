// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

private const val HURRIED = "demo.orders.release_in_a_minute"

/** The engine with exactly the settings that ship, under what a long day brings. */
class ShippedWorkflowSpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<String>()
        val answers = CopyOnWriteArrayList<String>()
        beforeEach {
            calls.clear()
            answers.clear()
        }

        fun call(length: Duration) =
            write {
                calls += "${it.run}"
                Thread.sleep(length.toMillis())
                answers += "${it.run}"
                StepAnswer.Done()
            }

        fun steps(length: Duration) =
            linkedMapOf("read_type" to read(), "release" to call(length), "read_tail" to read())

        val asBefore =
            listOf(
                "read_type finished ok - 1",
                "release finished ok done_confirmed 1",
                "read_tail finished ok - 1",
            )

        // One spec for three cases, because each needs the same two minutes.
        "a call of 120 s is made once; a deadline during it is kept; a new version leaves both runs on theirs" {
            val long = Duration.ofSeconds(120)
            val served =
                Served(
                    StandIns(steps(long), Duration.ofMinutes(5)),
                    StandIns(steps(long), Duration.ofSeconds(60), HURRIED, "wf_demo_orders_hurried_0a1b2c3d4e5f"),
                )
            replicas(served) { a, b ->
                val patient = a.request("patient")
                val hurried = b.request("hurried", workflow = HURRIED)
                await("both calls are in flight") { calls.takeIf { it.size == 2 } }

                val newer =
                    StandIns(
                        linkedMapOf("read_type" to read(), "read_extra" to read(), "read_tail" to read()),
                        key = "wf_demo_orders_release_order_ffffffffffff",
                    )
                served.serve(newer)
                listOf(a, b).forEach { it.engine.deploy(newer.workflow) }
                val fresh = b.request("fresh")
                b.sealed(fresh).text("status") shouldBe "done"
                b.journal(fresh) shouldContainExactly
                    listOf("read_type finished ok - 1", "read_extra finished ok - 1", "read_tail finished ok - 1")

                val missed = b.sealed(hurried, Duration.ofSeconds(70))
                missed.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                b
                    .rows(
                        "SELECT extract(epoch FROM sealed_at - deadline) FROM automation.runs WHERE id = ?",
                        hurried,
                    ) { it.getDouble(1) }
                    .single() shouldBeLessThan 2.0
                // A minute in, twice the time a lock lasts.
                a
                    .rows("SELECT lock_exp_time_ FROM engine.act_ru_job WHERE lock_owner_ IS NOT NULL") {
                        it.getTimestamp(1).time
                    }.max() shouldBeGreaterThan System.currentTimeMillis()

                a.sealed(patient, Duration.ofSeconds(80)).text("status") shouldBe "done"
                a.journal(patient) shouldContainExactly asBefore
                await("the late answer came") { answers.takeIf { it.size == 2 } }
                a.engineIsEmpty()
                b.result(hurried) shouldBe missed
                b.journal(hurried).last() shouldBe "release not_confirmed done_not_confirmed 1"
                calls.sorted() shouldContainExactly listOf("$patient", "$hurried").sorted()
            }
        }

        "every database connection is cut during the calls: each run ends well and each write is sent once" {
            replicas(StandIns(steps(Duration.ofSeconds(3)), Duration.ofMinutes(5))) { a, b ->
                val runs = (1..6).map { (if (it % 2 == 0) a else b).request("r$it") }
                await("the calls are in flight") { calls.takeIf { it.size == 6 } }
                LedgerTestDb.cutConnections()
                Thread.sleep(1000)
                runs.forEach {
                    a.sealed(it, Duration.ofSeconds(60)).text("status") shouldBe "done"
                    a.journal(it) shouldContainExactly asBefore
                }
                calls.sorted() shouldContainExactly runs.map { "$it" }.sorted()
                a.engineIsEmpty()
            }
        }
    })
