// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.*
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.config.RetentionConfig
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.*
import org.tatrman.automation.staging.*
import java.nio.file.Files
import java.time.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StagingRetentionSpec :
    StringSpec({
        LedgerTestDb.ready()
        val t0 = Instant.parse("2026-10-23T12:00:00Z")
        val clock = MutableClock(t0)
        val config = RetentionConfig(24, 1, 400)
        val ledger = Ledger(Duration.ofDays(3), clock)
        val retention = StagingRetention(config, clock)
        val decision = EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList())
        beforeEach {
            LedgerTestDb.reset()
            clock.now = t0
        }

        fun open() = ledger.claimRun(RunOpen("release_order", dryRun = true, callerSubject = "owner")).runId

        fun output(id: UUID) = RunOutput(id, "i", "rows", 1, 1, "runs/$id/i.rows.arrow", "sha256:x")

        fun released(id: UUID) =
            transaction {
                RunOutputs.selectAll().where { RunOutputs.run eq id }.single()[RunOutputs.releasedAt]
            }

        "closed staging survives the grace boundary then releases without changing durable evidence" {
            val root = Files.createTempDirectory("au-retention-close")
            val store = LocalStagingStore(root)
            val id = open()
            OldRuns.output(output(id))
            store.putIfAbsent(output(id).path!!, byteArrayOf(1))
            store.putIfAbsent("runs/$id/orphan.arrow", byteArrayOf(2))
            OldRuns.evaluated(id, decision, t0, OldBatch(emptyList()))
            OldRuns.close(id, "preview", t0)
            val protocol = ledger.readProtocol(id, "owner")
            val batch = ledger.readRunBatch(id, "owner")
            val progress = ledger.readRunProgress(id, "owner")
            clock.now = t0.plusSeconds(3600).minusNanos(1000)
            retention.candidates() shouldBe emptyList()
            retention.fence(id) shouldBe false
            clock.now = t0.plusSeconds(3600)
            retention.candidates() shouldBe listOf(id)
            StagingSweeper(retention, store).sweep()
            Files.exists(root.resolve("runs/$id")) shouldBe false
            released(id)!!.toInstant() shouldBe clock.now
            clock.now = t0.plusSeconds(90000)
            val restarted = Ledger(Duration.ofDays(3), clock)
            restarted.readProtocol(id, "owner") shouldBe protocol
            restarted.readRunBatch(id, "owner") shouldBe batch
            restarted.readRunProgress(id, "owner") shouldBe progress
            StagingSweeper(StagingRetention(config, clock), store).sweep()
            released(id)!!.toInstant() shouldBe t0.plusSeconds(3600)
        }

        "abandoned runs release immediately, while fresh failed and waiting runs retain staging" {
            val abandoned = open()
            val failed = open()
            val waiting = open()
            OldRuns.move(abandoned, RunStatus.ABANDONED, t0)
            OldRuns.move(failed, RunStatus.FAILED, t0)
            OldRuns.move(waiting, RunStatus.WAITING, t0)
            retention.candidates() shouldBe listOf(abandoned)
            retention.fence(abandoned) shouldBe true
            retention.fence(failed) shouldBe false
            retention.fence(waiting) shouldBe false
            // Retention does not abandon WAITING or mutate its task lifecycle; the global blob lifetime still applies.
            clock.now = t0.plusSeconds(86400).minusNanos(1000)
            retention.candidates().toSet() shouldBe setOf(abandoned)
            clock.now = t0.plusSeconds(86400)
            retention.candidates().toSet() shouldBe setOf(abandoned, failed, waiting)
            retention.fence(waiting) shouldBe true
            runStatus(waiting) shouldBe RunStatus.WAITING
        }

        "a run is released at the global expiry before its outputs are deleted" {
            val id = open()
            OldRuns.output(output(id))
            clock.now = t0.plusSeconds(86400)
            retention.fence(id) shouldBe true

            released(id) shouldBe null // The tombstone is not a claim that deletion succeeded.
            retention.sweep(id) { it shouldBe id }
            released(id)!!.toInstant() shouldBe clock.now
        }

        "store failure after partial deletion preserves the fence and retries the unreleased index after restart" {
            val root = Files.createTempDirectory("au-retention-retry")
            val store = LocalStagingStore(root)
            val id = open()
            OldRuns.output(output(id))
            store.putIfAbsent(output(id).path!!, byteArrayOf(1))
            OldRuns.move(id, RunStatus.ABANDONED, t0)
            retention.fence(id) shouldBe true
            shouldThrow<IllegalStateException> {
                retention.sweep(id) {
                    store.deleteRun(it)
                    error("store acknowledgement lost")
                }
            }
            released(id) shouldBe null
            transaction {
                Runs
                    .selectAll()
                    .where { Runs.id eq id }
                    .single()[Runs.stagingReleasedAt]!!
                    .toInstant()
            } shouldBe
                t0
            // Simulate a delayed blob put that began before the fence and never published an output row.
            store.putIfAbsent("runs/$id/late.arrow", byteArrayOf(2))
            val restarted = StagingRetention(config, clock)
            restarted.fence(id) shouldBe true
            restarted.sweep(id, store::deleteRun)
            Files.exists(root.resolve("runs/$id")) shouldBe false
            released(id)!!.toInstant() shouldBe t0
            store.putIfAbsent("runs/$id/even-later.arrow", byteArrayOf(3))
            StagingSweeper(restarted, store).sweep()
            Files.exists(root.resolve("runs/$id")) shouldBe false
        }

        "UUID prefixes ignore malicious ledger paths and never remove another run's blobs" {
            val root = Files.createTempDirectory("au-retention-paths")
            val store = LocalStagingStore(root)
            val id = open()
            val other = open()
            OldRuns.output(output(id).copy(path = "runs/$other/keep.arrow"))
            store.putIfAbsent("runs/$other/keep.arrow", byteArrayOf(4))
            store.putIfAbsent("runs/$id/unindexed.arrow", byteArrayOf(5))
            OldRuns.move(id, RunStatus.ABANDONED, t0)
            StagingSweeper(retention, store).sweep()
            Files.exists(root.resolve("runs/$id")) shouldBe false
            store.get("runs/$other/keep.arrow").toList() shouldBe listOf<Byte>(4)
            released(id)!!.toInstant() shouldBe t0
            retention.fence(other) shouldBe false
        }

        "bounded scans prioritize unattempted runs even when an earlier cleanup keeps failing" {
            val ids = (1..4).map { open().also { OldRuns.move(it, RunStatus.ABANDONED, t0) } }
            val first = retention.candidates(1).single()
            retention.fence(first) shouldBe true
            shouldThrow<IllegalStateException> { retention.sweep(first) { error("unavailable") } }
            val second = retention.candidates(1).single()
            (second != first) shouldBe true
            retention.fence(second) shouldBe true
            clock.now = t0.plusSeconds(1)
            val next = retention.candidates(2)
            next.toSet() shouldBe ids.toSet() - setOf(first, second)
            shouldThrow<IllegalArgumentException> { retention.candidates(0) }
            shouldThrow<IllegalStateException> { transaction { retention.fence(first) } }
            shouldThrow<IllegalStateException> { transaction { retention.sweep(first) {} } }
            shouldThrow<IllegalStateException> { transaction { retention.candidates() } }
        }

        /** A run of the workflow engine; [sealed] with its end that many hours after its start. */
        fun workflow(
            dry: Boolean = false,
            deadline: Long = 1,
            sealed: Double? = null,
            status: String = "closed",
            kind: String = "workflow",
        ): UUID =
            UUID.randomUUID().also { id ->
                LedgerTestDb.ready().getDataSource().readCommitted {
                    val end = sealed?.let { hours -> t0.plusSeconds((hours * 3600).toLong()).toString() }
                    it.exec(
                        "INSERT INTO automation.runs (id, kind, recipe, workflow, status, client, request_id, " +
                            "content_hash, key, dry_run, caller_principal, started_at, deadline, sealed_at, " +
                            "ended_at, result, raw_call) " +
                            "VALUES (?, ?, 'r', 'r', ?, 'c', ?, 'h', '{}', ?, 'p', ?::timestamptz, ?::timestamptz, ?::timestamptz, ?::timestamptz, ?::jsonb, ?::jsonb)",
                        id,
                        kind,
                        if (sealed == null) "running" else status,
                        "$id",
                        dry,
                        "$t0",
                        "${t0.plusSeconds(deadline * 3600)}",
                        end,
                        end,
                        end?.let { "{}" },
                        if (kind == "raw") "{}" else null,
                    )
                }
            }

        /** Nothing is due a moment before [hours] after the start, and the run is at that hour. */
        fun UUID.isReleasedAfter(hours: Long) {
            clock.now = t0.plusSeconds(hours * 3600).minusNanos(1000)
            retention.candidates() shouldBe emptyList()
            retention.fence(this) shouldBe false
            clock.now = t0.plusSeconds(hours * 3600)
            retention.candidates() shouldBe listOf(this)
            retention.fence(this) shouldBe true
            LedgerTestDb.reset()
        }

        "a dry run of a workflow stands for the staging's time after its start, however it ended" {
            workflow(dry = true, sealed = 0.1).isReleasedAfter(24)
            workflow(dry = true, sealed = 0.1, status = "failed").isReleasedAfter(24)
            // And never less than the grace after its end.
            workflow(dry = true, deadline = 40, sealed = 30.0).isReleasedAfter(31)
            workflow(dry = true, deadline = 40, sealed = 24.0, status = "failed").isReleasedAfter(25)
        }

        "a workflow that wrote is released after the grace when it ended well, and else after the staging's time" {
            workflow(sealed = 2.0).isReleasedAfter(3)
            workflow(sealed = 2.0, status = "failed").isReleasedAfter(24)
        }

        "a workflow that is not sealed keeps its sets until the staging's time after its deadline" {
            workflow(deadline = 72).isReleasedAfter(96)
            workflow(dry = true, deadline = 2).isReleasedAfter(26)
        }

        "a direct call is no workflow, and is released as before" {
            workflow(kind = "call", deadline = 72).isReleasedAfter(24)
            workflow(kind = "raw", dry = true, sealed = 2.0).isReleasedAfter(3)
        }

        "concurrent sweepers serialize on the run row" {
            val id = open()
            OldRuns.output(output(id))
            OldRuns.move(id, RunStatus.ABANDONED, t0)
            retention.fence(id) shouldBe true
            val entered = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val first =
                    pool.submit {
                        retention.sweep(id) {
                            entered.countDown()
                            check(finish.await(10, TimeUnit.SECONDS))
                        }
                    }
                check(entered.await(5, TimeUnit.SECONDS))
                val second = pool.submit { retention.sweep(id) {} }
                second.isDone shouldBe false
                finish.countDown()
                first.get(10, TimeUnit.SECONDS)
                second.get(10, TimeUnit.SECONDS)
                released(id)!!.toInstant() shouldBe t0
            } finally {
                finish.countDown()
                pool.shutdownNow()
            }
        }
    })
