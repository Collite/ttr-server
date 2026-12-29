// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.Logged
import org.tatrman.automation.OwnTemporaryFiles
import org.tatrman.automation.config.WorkflowConfig
import org.tatrman.automation.journal.Pause
import org.tatrman.automation.workflow.WorkflowRig.Companion.replicas
import org.tatrman.automation.workflow.WorkflowRig.Companion.rig
import java.io.File
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import java.util.concurrent.Executors
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.io.path.exists

/** The engine in the service: its start, its sessions, and the places that reach past its public API. */
class WorkflowEngineSpec :
    StringSpec({
        val one = StandIns(mapOf("a" to read()))

        "a file deployed again under its process key makes no second version" {
            rig(one) {
                repeat(2) { _ -> it.engine.deploy(one.all().single()) }
                it.rows(
                    "SELECT d.name_, p.key_, p.version_ FROM engine.act_re_deployment d " +
                        "LEFT JOIN engine.act_re_procdef p ON p.deployment_id_ = d.id_",
                ) { r -> Triple(r.getString(1), r.getString(2), r.getInt(3)) } shouldBe
                    one.workflow.processKey.let { key -> listOf(Triple(key, key, 1)) }
            }
        }

        "a step outlasts the database's limits on idle and long transactions" {
            WorkflowRig.reset()
            val limits = listOf("idle_in_transaction_session_timeout", "transaction_timeout")
            LedgerTestDb.asSuperuser { s -> limits.forEach { s.execute("ALTER DATABASE automation SET $it = '1s'") } }
            try {
                lateinit var rig: WorkflowRig
                val open = CopyOnWriteArrayList<Int>()
                val slow =
                    StandIns(
                        mapOf(
                            "a" to
                                write {
                                    Thread.sleep(3000)
                                    // Asked here: had the session been ended, the journal would still save the run.
                                    open +=
                                        rig.rows(
                                            "SELECT count(*) FROM pg_stat_activity " +
                                                "WHERE state = 'idle in transaction' AND now() - xact_start > interval '2 seconds'",
                                        ) { r -> r.getInt(1) }
                                    StepAnswer.Done()
                                },
                        ),
                    )
                WorkflowRig(slow).use {
                    rig = it
                    it.engine.start()
                    val result = it.sealed(it.request("r"))
                    result.text("status") shouldBe "done"
                    result
                        .getValue("effects")
                        .jsonArray
                        .single()
                        .jsonObject
                        .text("effect") shouldBe "done_confirmed"
                    it.rows("SELECT attempt FROM automation.effects") { r -> r.getInt(1) } shouldBe listOf(1)
                    open shouldContainExactly listOf(1)
                }
            } finally {
                LedgerTestDb.asSuperuser { s -> limits.forEach { s.execute("ALTER DATABASE automation RESET $it") } }
            }
        }

        "a step whose connection breaks is one line with the run, the step, the class and the database's code" {
            lateinit var db: DataSource
            val entries = AtomicInteger()
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            read {
                                if (entries.incrementAndGet() == 1) {
                                    db.connection.use { c ->
                                        c.query("SELECT pg_terminate_backend(pg_backend_pid())") {}
                                    }
                                }
                                StepAnswer.Done()
                            },
                    ),
                )
            Logged().use { logged ->
                rig(steps, start = false) {
                    db = it.db
                    it.engine.start()
                    val run = it.request("r")
                    it.sealed(run).text("status") shouldBe "done"
                    logged.ofSteps() shouldBe
                        listOf("run $run: the step a broke: org.postgresql.util.PSQLException sqlstate=57P01")
                }
            }
        }

        "a database that refuses the engine's session settings stops the start, and the message says so" {
            shouldThrow<IllegalStateException> {
                WorkflowEngine(
                    LedgerTestDb.config,
                    LedgerTestDb.ready().getDataSource(),
                    Served(),
                    WorkflowConfig("replica-0"),
                    Pause(LedgerTestDb.ready().getDataSource()),
                    sessionSql = "SET no_such_setting = 0",
                )
            }.message shouldContain "the database refused such a session"
        }

        "a start that fails leaves no run behind" {
            rig(one, start = false) {
                // Not deployed: the engine refuses after the run's row was written on its connection.
                shouldThrowAny { it.request("r") }
                it.rows("SELECT count(*) FROM automation.runs") { r -> r.getInt(1) } shouldBe listOf(0)
            }
        }

        "a run has one instance: the database refuses a second" {
            rig(one, start = false) {
                it.engine.deploy(one.all().single())
                val run = it.request("r")
                shouldThrowAny {
                    it.engine.start(one.all().single(), run, Duration.ofMinutes(1)) { true }
                }
                it.rows("SELECT count(*) FROM engine.act_ru_execution WHERE parent_id_ IS NULL") { r ->
                    r.getInt(1)
                } shouldBe listOf(1)
            }
        }

        "a workflow used for the first time on a replica by two requests at once: the second waits until it is loaded" {
            val workflows = StandIns(linkedMapOf("a" to read()))
            val pool = Executors.newFixedThreadPool(2)
            replicas(workflows, start = false) { a, b ->
                a.engine.deploy(workflows.all().single())
                // As at a restart: the file is known, so nothing is deployed and nothing loaded.
                b.engine.deploy(workflows.all().single())
                val requests =
                    LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { other ->
                        other.autoCommit = false
                        // The engine reads this table last when it loads a definition.
                        other.exec("LOCK TABLE engine.act_ru_jobdef IN ACCESS EXCLUSIVE MODE")
                        val first = pool.submit<UUID> { b.request("first") }
                        await("the definition is being loaded") {
                            a
                                .rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") {
                                    it.getInt(1)
                                }.single()
                                .takeIf { it > 0 }
                        }
                        val second = pool.submit<UUID> { b.request("second") }
                        Thread.sleep(1000)
                        second.isDone shouldBe false
                        other.commit()
                        listOf(first, second)
                    }
                val runs = requests.map { it.get(20, TimeUnit.SECONDS) }
                b.engine.start()
                runs.forEach { b.sealed(it).text("status") shouldBe "done" }
            }
            pool.shutdown()
        }

        "the lock of a step in flight is renewed" {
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

                fun lockedUntil() =
                    it
                        .rows("SELECT lock_exp_time_ FROM engine.act_ru_job WHERE lock_owner_ = 'replica-0'") { r ->
                            r.getTimestamp(1).time
                        }.firstOrNull()
                await("the step is in flight") { it.journal(run).firstOrNull() }
                val first = checkNotNull(lockedUntil())
                await("the lock is renewed", Duration.ofSeconds(15)) {
                    lockedUntil()?.takeIf { t ->
                        t > first
                    }
                } shouldBeGreaterThan
                    first
                go.countDown()
                it.sealed(run).text("status") shouldBe "done"
            }
        }

        "a step whose lock was lost before it began is left to its new owner; the first replica has one job thread" {
            val calls = CopyOnWriteArrayList<UUID>()
            val gates = List(2) { CountDownLatch(1) }
            val steps =
                StandIns(
                    mapOf(
                        "a" to
                            write {
                                calls += it.run
                                gates[calls.size - 1].await()
                                StepAnswer.Done()
                            },
                    ),
                )
            replicas(steps, first = WorkflowConfig("replica-0", threads = 1), start = false) { a, b ->
                try {
                    a.engine.start()
                    val first = a.request("first")
                    await("the only job thread is in a call") { calls.firstOrNull() }
                    val second = a.request("second")

                    // Waiting in the first replica's queue its lock is not renewed; here it lapses at once.
                    fun lapse() =
                        a.execute(
                            "UPDATE engine.act_ru_job j SET lock_exp_time_ = now() - interval '1 minute' " +
                                "FROM engine.act_ru_execution e WHERE e.id_ = j.process_instance_id_ " +
                                "AND e.business_key_ = ? AND j.lock_owner_ = 'replica-0'",
                            second.toString(),
                        )
                    await("the first replica has queued the second run's step") { lapse().takeIf { it > 0 } }
                    b.engine.start()
                    await("the other replica performs it") {
                        lapse()
                        calls.getOrNull(1)
                    } shouldBe second
                    gates[0].countDown()
                    a.sealed(first).text("status") shouldBe "done"
                    // The first replica's thread is free and has taken the second run's step from its queue.
                    Thread.sleep(3000)
                    a.journal(second) shouldContainExactly listOf("a started - 1")
                    gates[1].countDown()
                    a.sealed(second).text("status") shouldBe "done"
                    a.journal(second) shouldContainExactly listOf("a finished ok done_confirmed 1")
                    calls shouldContainExactly listOf(first, second)
                } finally {
                    gates.forEach { it.countDown() }
                }
            }
        }

        "at start a process releases the locks of its dead predecessor, and nobody else's" {
            rig(StandIns(linkedMapOf("a" to read())), start = false) {
                it.engine.deploy(it.workflows.all().single())
                val runs = listOf("replica-0", "replica-1").associateWith { owner -> it.request(owner) }
                runs.forEach { (owner, run) ->
                    it.execute(
                        "UPDATE engine.act_ru_job j SET lock_owner_ = ?, lock_exp_time_ = now() + interval '1 hour' " +
                            "FROM engine.act_ru_execution e WHERE e.id_ = j.process_instance_id_ AND e.business_key_ = ?",
                        owner,
                        run.toString(),
                    )
                }
                it.engine.start()
                it.sealed(runs.getValue("replica-0")).text("status") shouldBe "done"
                it.result(runs.getValue("replica-1")) shouldBe null
            }
        }

        "a process killed with a write in flight: the next one takes the run up and seals it" {
            WorkflowRig.reset()
            LedgerTestDb.ready()
            val marker = Files.createTempDirectory("killed-process").resolve("in-flight")
            val log = File.createTempFile("killed-process", ".log")
            val db = LedgerTestDb.config
            val process =
                ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    OwnTemporaryFiles.option,
                    "-Xmx512m",
                    "-cp",
                    System.getProperty("java.class.path"),
                    KilledProcess::class.java.name,
                    db.getString("host"),
                    db.getString("port"),
                    marker.toString(),
                ).redirectErrorStream(true).redirectOutput(log).start()
            try {
                val run =
                    await("the write is in flight; its process says: ${log.path}", Duration.ofSeconds(90)) {
                        check(process.isAlive) { "the process ended by itself:\n${log.readText().takeLast(3000)}" }
                        marker.takeIf { it.exists() }?.let { UUID.fromString(Files.readString(it)) }
                    }
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS) shouldBe true
                WorkflowRig(KilledProcess.workflows { error("the write was sent a second time") }).use {
                    it.journal(run).last() shouldBe "release started - 1"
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
                    it.journal(run) shouldContainExactly
                        listOf(
                            "read_type finished ok - 1",
                            "release not_confirmed ok done_not_confirmed 1",
                            "read_tail finished ok - 1",
                        )
                }
            } finally {
                process.destroyForcibly()
            }
        }
    })
