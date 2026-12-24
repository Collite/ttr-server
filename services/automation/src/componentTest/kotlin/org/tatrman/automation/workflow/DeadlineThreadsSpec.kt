// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.Logged
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import java.time.Duration
import java.util.concurrent.CountDownLatch

/** A run is sealed when its deadline passes, whatever the engine's own threads are doing. */
class DeadlineThreadsSpec :
    StringSpec({
        /** A write that stays in its call until [gate] opens: enough of them hold every job thread. */
        fun held(
            gate: CountDownLatch,
            deadline: Duration = Duration.ofMinutes(5),
        ) = StandIns(
            linkedMapOf(
                "a" to
                    write {
                        gate.await()
                        StepAnswer.Done()
                    },
                "b" to read(),
            ),
            deadline,
        )

        fun WorkflowRig.inFlight(calls: Int) =
            await("$calls calls are in flight") {
                rows("SELECT count(*) FROM automation.effects WHERE state = 'started'") { it.getInt(1) }
                    .single()
                    .takeIf { it == calls }
            }

        fun kind(result: JsonObject) = result.getValue("failure").jsonObject.text("kind")

        "with every job thread in a call, runs are sealed at their deadline and the late answers change nothing" {
            val gate = CountDownLatch(1)
            rig(held(gate, Duration.ofSeconds(5))) {
                try {
                    val runs = (1..10).map { i -> it.request("r$i") }
                    it.inFlight(10)
                    val results = runs.map { run -> it.sealed(run) }
                    results.forEach { result -> kind(result) shouldBe "deadline" }
                    it.lateness().forEach { late -> late shouldBeLessThan 2.0 }
                    gate.countDown()
                    it.engineIsEmpty()
                    runs.map { run -> it.result(run) } shouldBe results
                    runs.flatMap { run -> it.journal(run) } shouldBe List(10) { "a not_confirmed done_not_confirmed 1" }
                } finally {
                    gate.countDown()
                }
            }
        }

        "a deadline timer without retries left, which the engine has given up on, is still fired" {
            val gate = CountDownLatch(1)
            rig(held(gate, Duration.ofSeconds(4))) {
                try {
                    val run = it.request("r")
                    it.inFlight(1)
                    it.execute("UPDATE engine.act_ru_job SET retries_ = 0 WHERE type_ = 'timer'") shouldBe 1
                    kind(it.sealed(run)) shouldBe "deadline"
                    it.lateness().single() shouldBeLessThan 2.0
                } finally {
                    gate.countDown()
                }
            }
        }

        "60 timers due at once on two replicas: each run is sealed once, and a timer the other one took is no error" {
            val gate = CountDownLatch(1)
            Logged().use { logged ->
                replicas(held(gate)) { a, b ->
                    try {
                        val runs = (1..60).map { i -> (if (i % 2 == 0) a else b).request("r$i") }
                        a.inFlight(20)
                        a.due(*runs.toTypedArray())
                        runs.forEach { run -> kind(a.sealed(run)) shouldBe "deadline" }
                        gate.countDown()
                        a.engineIsEmpty()
                        a.rows("SELECT count(*) FROM automation.run_protocol WHERE section = 'result' GROUP BY run") {
                            it.getInt(1)
                        } shouldBe List(60) { 1 }
                        logged.errors().shouldBeEmpty()
                        logged.ofDeadlines().shouldBeEmpty()
                    } finally {
                        gate.countDown()
                    }
                }
            }
        }

        "50 timers that always fail hold up no other; each is reported once, and fires when its fault is gone" {
            val gate = CountDownLatch(1)
            Logged().use { logged ->
                rig(held(gate)) {
                    try {
                        val broken = (1..50).map { i -> it.request("r$i") }
                        it.inFlight(10)
                        it.execute(
                            "UPDATE engine.act_ru_job SET handler_type_ = 'broken-' || handler_type_, retries_ = 20 " +
                                "WHERE type_ = 'timer'",
                        ) shouldBe 50
                        val healthy = it.request("healthy")
                        it.due(*broken.toTypedArray())
                        it.due(healthy)
                        kind(it.sealed(healthy, Duration.ofSeconds(2))) shouldBe "deadline"
                        Thread.sleep(5000)
                        // The engine counts each attempt. They come after 0, 0.5, 1.5 and 3.5 s, and not every 0.5 s.
                        it
                            .rows("SELECT min(retries_) FROM engine.act_ru_job WHERE type_ = 'timer'") { r ->
                                r.getInt(1)
                            }.single() shouldBeGreaterThan 14
                        broken.mapNotNull { run -> it.result(run) }.shouldBeEmpty()
                        logged.ofDeadlines().size shouldBe 50
                        it.execute(
                            "UPDATE engine.act_ru_job SET handler_type_ = replace(handler_type_, 'broken-', '') " +
                                "WHERE type_ = 'timer'",
                        ) shouldBe 50
                        broken.forEach { run -> kind(it.sealed(run)) shouldBe "deadline" }
                    } finally {
                        gate.countDown()
                    }
                }
            }
        }

        "the database is cut while a deadline is being kept: the run is sealed, and so is the next one" {
            val gate = CountDownLatch(1)
            rig(held(gate)) {
                try {
                    val (first, next) = (1..10).map { i -> it.request("r$i") }
                    it.inFlight(10)
                    it.holding(first) { pid, release ->
                        LedgerTestDb.cutConnections(except = pid)
                        release()
                    }
                    Thread.sleep(1000)
                    kind(it.sealed(first)) shouldBe "deadline"
                    it.due(next)
                    kind(it.sealed(next, Duration.ofSeconds(3))) shouldBe "deadline"
                } finally {
                    gate.countDown()
                }
            }
        }

        "a deadline passes during an outage of 40 s: the run is sealed after it, and both threads go on" {
            val gate = CountDownLatch(1)
            rig(held(gate)) {
                try {
                    val (during, stuck, other) = (1..10).map { i -> it.request("r$i") }
                    it.inFlight(10)
                    it.due(during, after = Duration.ofSeconds(10))
                    LedgerTestDb.outage { Thread.sleep(40_000) }
                    kind(it.sealed(during, Duration.ofSeconds(40))) shouldBe "deadline"
                    // One thread waits with the first of these; the second run needs the other.
                    it.holding(stuck) { _, release ->
                        it.due(other)
                        kind(it.sealed(other, Duration.ofSeconds(3))) shouldBe "deadline"
                        it.result(stuck) shouldBe null
                        release()
                    }
                    kind(it.sealed(stuck)) shouldBe "deadline"
                } finally {
                    gate.countDown()
                }
            }
        }
    })
