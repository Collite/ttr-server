// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.config.WorkflowConfig
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A process is killed at the points where the journal, the call and the engine could disagree. */
class KillPointsSpec :
    StringSpec({
        fun JsonObject.effects() =
            getValue("effects").jsonArray.map { it.jsonObject }.map { "${it.text("step")} ${it.text("effect")}" }

        fun writes(
            dir: Path,
            run: UUID,
        ) = HeldProcess.writes(dir).filter { it.startsWith("$run ") }.map { it.substringAfter(' ') }

        /** One run in a process of its own up to the point where [until] returns; then the process dies. */
        fun killed(
            hold: String,
            until: (HeldProcess, WorkflowRig, UUID) -> Unit,
            then: (WorkflowRig, UUID, Path) -> Unit,
        ) {
            WorkflowRig.reset()
            val dir = Files.createTempDirectory("kill-points")
            WorkflowRig(HeldProcess.workflows(dir)).use { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val run = rig.request("killed")
                HeldProcess(dir, hold).use { until(it, rig, run) }
                rig.engine.start()
                then(rig, run, dir)
                rig.engineIsEmpty()
            }
        }

        fun WorkflowRig.waitsForLock() =
            rows("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'") { it.getInt(1) }
                .single()
                .takeIf { it > 0 }

        "before the journal says that the write is started: it is sent once, by the next process" {
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { other ->
                other.autoCommit = false
                killed(
                    hold = "fetch/write_y",
                    until = { process, rig, run ->
                        process.awaiting("the write before it is in flight") { writes(process.dir, run).firstOrNull() }
                        rig.execute(
                            "CREATE FUNCTION automation.held() RETURNS trigger LANGUAGE plpgsql AS " +
                                "'BEGIN PERFORM pg_advisory_xact_lock(42); RETURN NEW; END'",
                        )
                        rig.execute(
                            "CREATE TRIGGER held BEFORE INSERT ON automation.effects FOR EACH ROW " +
                                "WHEN (NEW.step_path = 'release') EXECUTE FUNCTION automation.held()",
                        )
                        other.createStatement().use { it.execute("SELECT pg_advisory_xact_lock(42)") }
                        process.open()
                        process.awaiting("the journal's row of the write is waited for") { rig.waitsForLock() }
                        rig.journal(run).none { it.startsWith("release") } shouldBe true
                        process.kill()
                        other.rollback()
                        rig.execute("DROP FUNCTION automation.held() CASCADE")
                    },
                    then = { rig, run, dir ->
                        rig.sealed(run).effects() shouldContainExactly
                            listOf("fetch/write_y done_confirmed", "release done_confirmed")
                        writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                    },
                )
            }
        }

        "the answer is stored and the engine has not committed: the write is not sent again and is confirmed" {
            LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { other ->
                other.autoCommit = false
                killed(
                    hold = "release",
                    until = { process, rig, run ->
                        process.awaiting("the write is in flight") { writes(process.dir, run).getOrNull(1) }
                        other.createStatement().use {
                            it.execute("SELECT id_ FROM engine.act_ru_job WHERE type_ <> 'timer' FOR UPDATE")
                        }
                        process.open()
                        process.awaiting("the answer is in the journal") {
                            rig.journal(run).firstOrNull { it.startsWith("release finished ok") }
                        }
                        process.awaiting("the engine waits to commit") { rig.waitsForLock() }
                        process.kill()
                        other.rollback()
                    },
                    then = { rig, run, dir ->
                        rig.sealed(run).effects() shouldContainExactly
                            listOf("fetch/write_y done_confirmed", "release done_confirmed")
                        writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                    },
                )
            }
        }

        "inside a called workflow: its write is not sent again, and the caller goes on" {
            killed(
                hold = "fetch/write_y",
                until = { process, _, run ->
                    process.awaiting("the called write is in flight") { writes(process.dir, run).firstOrNull() }
                    process.kill()
                },
                then = { rig, run, dir ->
                    val result = rig.sealed(run)
                    result.text("status") shouldBe "done"
                    result.effects() shouldContainExactly
                        listOf("fetch/write_y done_not_confirmed", "release done_confirmed")
                    writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                },
            )
        }

        /** As [killed], with another instance at work when the process dies: it takes the run up by itself. */
        fun killedBeside(
            hold: String,
            until: (HeldProcess, WorkflowRig, UUID) -> Any?,
            /** Before the process starts, and after the run was asked for. */
            prepare: (WorkflowRig) -> Unit = {},
            killed: (WorkflowRig) -> Unit = {},
            then: (WorkflowRig, UUID, Path) -> Unit,
        ) {
            WorkflowRig.reset()
            val dir = Files.createTempDirectory("kill-beside")
            WorkflowRig(HeldProcess.workflows(dir), WorkflowConfig("replica-1")).use { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val run = rig.request("killed")
                prepare(rig)
                HeldProcess(dir, hold).use {
                    until(it, rig, run)
                    rig.engine.start()
                    it.kill()
                    killed(rig)
                }
                // The dead one's lock has to lapse first.
                rig.sealed(run, Duration.ofSeconds(90))
                then(rig, run, dir)
                rig.engineIsEmpty()
            }
        }

        val journal =
            listOf("read_type", "fetch", "fetch/read_a", "fetch/write_y", "release", "read_tail").map { "$it finished" }

        fun WorkflowRig.states(run: UUID) = journal(run).map { it.split(' ').take(2).joinToString(" ") }

        for (time in 1..3) {
            "beside another instance, before the called workflow begins: it begins there, with one row ($time)" {
                LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { other ->
                    other.autoCommit = false
                    killedBeside(
                        hold = "",
                        until = { process, rig, run ->
                            process.awaiting("the row is there, and the engine waits to commit") {
                                rig.waitsForLock()?.takeIf { rig.journal(run).size == 2 }
                            }
                            rig.journal(run) shouldContainExactly
                                listOf("read_type finished ok - 1", "fetch started - 1")
                        },
                        prepare = {
                            other.createStatement().use { s -> s.execute("SELECT pg_advisory_xact_lock(42)") }
                            it.execute(
                                "CREATE FUNCTION automation.held() RETURNS trigger LANGUAGE plpgsql AS " +
                                    "'BEGIN PERFORM pg_advisory_xact_lock(42); RETURN NEW; END'",
                            )
                            // The called process gets its time in the transaction that begins it.
                            it.execute(
                                "CREATE TRIGGER held BEFORE INSERT ON engine.act_ru_variable FOR EACH ROW " +
                                    "WHEN (NEW.name_ = 'ttr_deadline') EXECUTE FUNCTION automation.held()",
                            )
                        },
                        killed = {
                            other.rollback()
                            it.execute("DROP FUNCTION automation.held() CASCADE")
                        },
                        then = { rig, run, dir ->
                            rig.result(run)?.text("status") shouldBe "done"
                            rig.states(run) shouldContainExactly journal
                            writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                        },
                    )
                }
            }

            "beside another instance, inside the called workflow: its write is not sent again ($time)" {
                killedBeside(
                    hold = "fetch/write_y",
                    until = { process, _, run ->
                        process.awaiting("the called write is in flight") { writes(process.dir, run).firstOrNull() }
                    },
                    then = { rig, run, dir ->
                        rig.result(run)?.text("status") shouldBe "done"
                        rig.result(run)?.effects() shouldBe
                            listOf("fetch/write_y done_not_confirmed", "release done_confirmed")
                        rig.states(run) shouldContainExactly
                            journal.map { if ("write_y" in it) "fetch/write_y not_confirmed" else it }
                        writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                    },
                )
            }

            "beside another instance, after its last step: the caller goes on, and nothing is done twice ($time)" {
                LedgerTestDb.dataSource("automation", "automation", "automation").connection.use { other ->
                    other.autoCommit = false
                    killedBeside(
                        hold = "fetch/write_y",
                        until = { process, rig, run ->
                            process.awaiting("the called write is in flight") { writes(process.dir, run).firstOrNull() }
                            other.createStatement().use {
                                it.execute("SELECT id_ FROM engine.act_ru_job WHERE type_ <> 'timer' FOR UPDATE")
                            }
                            process.open()
                            process.awaiting("the called workflow has its end in the journal") {
                                rig.journal(run).firstOrNull { it == "fetch finished ok - 1" }
                            }
                            process.awaiting("the engine waits to commit") { rig.waitsForLock() }
                        },
                        killed = { other.rollback() },
                        then = { rig, run, dir ->
                            rig.result(run)?.effects() shouldBe
                                listOf("fetch/write_y done_confirmed", "release done_confirmed")
                            rig.states(run) shouldContainExactly journal
                            writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                        },
                    )
                }
            }
        }

        "the deadline passes while no process runs: the next one seals the run and sends nothing" {
            killed(
                hold = "release",
                until = { process, rig, run ->
                    process.awaiting("the write is in flight") { writes(process.dir, run).getOrNull(1) }
                    process.kill()
                    rig.due(run)
                },
                then = { rig, run, dir ->
                    val result = rig.sealed(run)
                    result.text("status") shouldBe "failed"
                    result.getValue("failure").jsonObject.text("kind") shouldBe "deadline"
                    result.effects() shouldContainExactly
                        listOf("fetch/write_y done_confirmed", "release done_not_confirmed")
                    writes(dir, run) shouldContainExactly listOf("fetch/write_y", "release")
                },
            )
        }

        "200 runs on two replicas, one is killed half-way: every run ends and no write is sent twice" {
            WorkflowRig.reset()
            val dir = Files.createTempDirectory("kill-half-way")
            WorkflowRig(HeldProcess.workflows(dir), WorkflowConfig("replica-1")).use { rig ->
                rig.workflows.all().forEach(rig.engine::deploy)
                val pool = Executors.newFixedThreadPool(8)
                val runs = (1..200).map { i -> pool.submit<UUID> { rig.request("half-$i") } }.map { it.get() }
                pool.shutdown()
                pool.awaitTermination(1, TimeUnit.MINUTES)
                HeldProcess(dir).use { other ->
                    other.awaiting("the other replica works") { HeldProcess.writes(dir).size.takeIf { it > 20 } }
                    rig.engine.start()
                    other.awaiting("half of the runs have ended") { rig.lateness().size.takeIf { it >= 100 } }
                    other.kill()
                }
                runs.forEach { rig.sealed(it, Duration.ofSeconds(90)).text("status") shouldBe "done" }
                val writes = HeldProcess.writes(dir)
                writes.toSet() shouldHaveSize writes.size
                val by =
                    rig
                        .rows("SELECT replica, count(*) FROM automation.effects GROUP BY 1") {
                            it.getString(1) to
                                it.getInt(2)
                        }.toMap()
                by.getValue("replica-0") shouldBeGreaterThan 0
                by.getValue("replica-1") shouldBeGreaterThan 0
                rig.engineIsEmpty()
            }
        }

        "300 requests at once on two replicas: none is refused, and every run ends" {
            val dir = Files.createTempDirectory("many-starts")
            WorkflowRig.replicas(HeldProcess.workflows(dir)) { a, b ->
                val pool = Executors.newFixedThreadPool(8)
                val runs =
                    (1..300)
                        .map { i -> pool.submit<UUID> { (if (i % 2 == 0) a else b).request("many-$i") } }
                        .map { it.get() }
                pool.shutdown()
                runs.toSet() shouldHaveSize 300
                // Well below the 30 s a job waits when its first try ends in an exception.
                runs.forEach { a.sealed(it).text("status") shouldBe "done" }
                HeldProcess.writes(dir).let { it.toSet() shouldHaveSize it.size }
                HeldProcess.writes(dir) shouldHaveSize 600
                a.engineIsEmpty()
            }
        }
    })
