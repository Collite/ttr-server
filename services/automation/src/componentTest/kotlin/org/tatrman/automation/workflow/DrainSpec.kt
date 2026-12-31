// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.typesafe.config.ConfigValueFactory
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.SilentProxy
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A replica that stops, on the engine's own tables. It fails when an engine upgrade changes what the drain relies on. */
class DrainSpec :
    StringSpec({
        val calls = CopyOnWriteArrayList<UUID>()
        beforeEach { calls.clear() }

        fun held(gate: CountDownLatch) =
            StandIns(
                linkedMapOf(
                    "read_type" to read(),
                    "release" to
                        write {
                            calls += it.run
                            gate.await(60, TimeUnit.SECONDS)
                            StepAnswer.Done()
                        },
                    "read_tail" to read(),
                ),
                Duration.ofMinutes(5),
            )

        fun WorkflowRig.locked(replica: String): Int =
            rows("SELECT count(*) FROM engine.act_ru_job WHERE lock_owner_ = ?", replica) { it.getInt(1) }.single()

        "the jobs not started are free at once, and the step in flight keeps its lock for as long as it runs" {
            val gate = CountDownLatch(1)
            val short =
                WorkflowConfig(
                    "replica-0",
                    threads = 1,
                    lockTime = Duration.ofSeconds(3),
                    lockRenew = Duration.ofSeconds(1),
                )
            replicas(held(gate), first = short, start = false) { a, b ->
                a.engine.start()
                val runs = (1..4).map { a.request("r$it") }
                await(
                    "one call is in flight and other jobs are held",
                ) { (calls.size == 1 && a.locked("replica-0") > 1).takeIf { it } }
                val stopping = Executors.newSingleThreadExecutor()
                try {
                    val drained = stopping.submit<Boolean> { a.engine.drain() }
                    await("only the job of the step in flight is locked", Duration.ofSeconds(2)) {
                        a.locked("replica-0").takeIf { it == 1 }
                    }
                    b.engine.start()
                    // Three times the time a lock lasts.
                    await("the other replica has entered the other runs") { calls.takeIf { it.size == 4 } }
                    Thread.sleep(9_000)
                    drained.isDone shouldBe false
                    calls.sorted() shouldContainExactly runs.sorted()

                    gate.countDown()
                    drained.get(10, TimeUnit.SECONDS) shouldBe true
                    a.locked("replica-0") shouldBe 0
                    runs.forEach { b.sealed(it).text("status") shouldBe "done" }
                    b
                        .rows(
                            "SELECT count(*) FROM automation.effects WHERE attempt > 1",
                        ) { it.getInt(1) }
                        .single() shouldBe
                        0
                    a
                        .rows(
                            "SELECT DISTINCT replica FROM automation.effects WHERE step_path = 'read_tail'",
                        ) { it.getString(1) }
                        .shouldContainExactly("replica-1")
                } finally {
                    gate.countDown()
                    stopping.shutdown()
                }
            }
        }

        "a job locked after the first hand-back is free again when the stop has ended" {
            val gate = CountDownLatch(1)
            WorkflowRig.reset()
            WorkflowRig(held(gate), WorkflowConfig("replica-0", threads = 1)).use { rig ->
                rig.engine.start()
                repeat(3) { rig.request("r$it") }
                await("one call is in flight and other jobs are held") {
                    (calls.size == 1 && rig.locked("replica-0") > 1).takeIf { it }
                }
                val stopping = Executors.newSingleThreadExecutor()
                try {
                    val drained = stopping.submit<Boolean> { rig.engine.drain() }
                    await("the other jobs are handed back") { rig.locked("replica-0").takeIf { it == 1 } }
                    // As a thread does that had taken a job from the queue just before, and then does not begin it.
                    rig.execute(
                        "UPDATE engine.act_ru_job SET lock_owner_ = 'replica-0', " +
                            "lock_exp_time_ = now() + interval '1 hour' WHERE lock_owner_ IS NULL AND type_ = 'message'",
                    ) shouldBe 2
                    gate.countDown()
                    drained.get(10, TimeUnit.SECONDS) shouldBe true
                    rig.locked("replica-0") shouldBe 0
                } finally {
                    gate.countDown()
                    stopping.shutdown()
                }
            }
        }

        "a stop without memory for its own first part still waits for the write in flight" {
            val gate = CountDownLatch(1)
            val broken =
                object : AppenderBase<ILoggingEvent>() {
                    override fun append(event: ILoggingEvent) {
                        if ("is stopping" in event.message) throw OutOfMemoryError("Java heap space")
                    }
                }.apply { start() }
            val log = LoggerFactory.getLogger(WorkflowEngine::class.java) as Logger
            WorkflowRig.rig(held(gate)) { rig ->
                val run = rig.request("held")
                await("the call is in flight") { calls.takeIf { it.size == 1 } }
                val stopping = Executors.newSingleThreadExecutor()
                log.addAppender(broken)
                try {
                    val drained = stopping.submit<Boolean> { rig.engine.drain() }
                    Thread.sleep(1_000)
                    drained.isDone shouldBe false
                    gate.countDown()
                    drained.get(10, TimeUnit.SECONDS) shouldBe true
                    rig.locked("replica-0") shouldBe 0
                    rig
                        .rows("SELECT effect FROM automation.effects WHERE run_id = ? AND step_path = 'release'", run) {
                            it.getString(1)
                        }.shouldContainExactly("done_confirmed")
                } finally {
                    log.detachAppender(broken)
                    gate.countDown()
                    stopping.shutdown()
                }
            }
        }

        "a deadline that passes while the last step is in flight is kept by the replica that is stopping" {
            val gate = CountDownLatch(1)
            WorkflowRig.rig(held(gate)) { rig ->
                val run = rig.request("late")
                await("the call is in flight") { calls.takeIf { it.size == 1 } }
                val stopping = Executors.newSingleThreadExecutor()
                try {
                    val drained = stopping.submit<Boolean> { rig.engine.drain() }
                    rig.due(run)
                    val result = rig.sealed(run, Duration.ofSeconds(5))
                    result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                    drained.isDone shouldBe false
                    gate.countDown()
                    drained.get(10, TimeUnit.SECONDS) shouldBe true
                } finally {
                    gate.countDown()
                    stopping.shutdown()
                }
            }
        }

        "the database is gone when the stop comes: the step in flight still ends" {
            val gate = CountDownLatch(1)
            WorkflowRig.reset()
            val real = LedgerTestDb.config
            val proxy = SilentProxy(real.getString("host"), real.getInt("port"))
            val db =
                real
                    .withValue("host", ConfigValueFactory.fromAnyRef("127.0.0.1"))
                    .withValue("port", ConfigValueFactory.fromAnyRef(proxy.localPort))
            WorkflowRig(held(gate), engineDb = db).use { rig ->
                rig.engine.start()
                rig.request("cut-off")
                await("the call is in flight") { calls.takeIf { it.size == 1 } }
                val stopping = Executors.newSingleThreadExecutor()
                try {
                    proxy.close()
                    val drained = stopping.submit<Boolean> { rig.engine.drain() }
                    Thread.sleep(2_000)
                    drained.isDone shouldBe false
                    gate.countDown()
                    // The engine gives up its commit; the step itself has ended.
                    drained.get(90, TimeUnit.SECONDS) shouldBe true
                } finally {
                    gate.countDown()
                    stopping.shutdown()
                }
            }
        }

        "the connections break just before the stop: the write in flight ends and is journalled" {
            val gate = CountDownLatch(1)
            WorkflowRig.reset()
            val real = LedgerTestDb.config
            SilentProxy(real.getString("host"), real.getInt("port")).use { proxy ->
                val db =
                    real
                        .withValue("host", ConfigValueFactory.fromAnyRef("127.0.0.1"))
                        .withValue("port", ConfigValueFactory.fromAnyRef(proxy.localPort))
                WorkflowRig(held(gate), engineDb = db).use { rig ->
                    rig.engine.start()
                    val run = rig.request("broken")
                    await("the call is in flight") { calls.takeIf { it.size == 1 } }
                    val stopping = Executors.newSingleThreadExecutor()
                    try {
                        proxy.cut()
                        val drained = stopping.submit<Boolean> { rig.engine.drain() }
                        Thread.sleep(2_000)
                        drained.isDone shouldBe false
                        gate.countDown()
                        drained.get(30, TimeUnit.SECONDS) shouldBe true
                        rig.journal(run).last() shouldBe "release finished ok done_confirmed 1"
                    } finally {
                        gate.countDown()
                        stopping.shutdown()
                    }
                }
            }
        }

        "a step longer than the longest one does not hold the stop up for ever" {
            val gate = CountDownLatch(1)
            WorkflowRig.reset()
            WorkflowRig(held(gate), WorkflowConfig("replica-0", longestStep = Duration.ofSeconds(2))).use { rig ->
                rig.engine.start()
                rig.request("too-long")
                await("the call is in flight") { calls.takeIf { it.size == 1 } }
                try {
                    rig.engine.drain() shouldBe false
                    rig.locked("replica-0") shouldBe 1
                } finally {
                    gate.countDown()
                }
            }
        }

        "a stop before anything ran, and a second one, are harmless" {
            WorkflowRig.rig(held(CountDownLatch(0)), start = false) {
                it.engine.drain() shouldBe true
                it.engine.drain() shouldBe true
            }
        }
    })
