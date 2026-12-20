// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.obs.AutomationTelemetry
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.VerdictSummary
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AbandonmentSpec :
    StringSpec({
        LedgerTestDb.ready()
        val t0 = Instant.parse("2026-10-23T10:00:00Z")
        val clock = MutableClock(t0)
        val budget = Duration.ofMinutes(30)
        val counted = Collections.synchronizedList(mutableListOf<String>())
        val endings = Collections.synchronizedList(mutableListOf<TerminalRun>())
        val ledger = Ledger(budget, clock, terminalRun = { endings += it }, abandoned = { counted += it.recipe })
        val result = EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList())
        val log = LedgerLog()
        afterSpec { log.close() }

        beforeEach {
            LedgerTestDb.reset()
            clock.now = t0
            counted.clear()
            endings.clear()
            log.reset()
        }

        fun open(
            key: String? = null,
            batch: Duration? = null,
            sync: Duration? = null,
        ) = ledger
            .claimRun(
                RunOpen("release_order", idempotencyKey = key, budgetBatch = batch, budgetSync = sync),
            ).runId

        fun status(id: UUID) = ledger.findRun(id)!!.status

        fun outputs(id: UUID) = transaction { RunOutputs.selectAll().where { RunOutputs.run eq id }.count() }

        fun output(
            id: UUID,
            port: String = "rows",
        ) = RunOutput(id, "placed", port, 1, 12, "runs/$id/$port.arrow", "sha256:abc")

        "clock abandonment covers every executing status and unkeyed runs at the strict grace boundary" {
            val ids =
                listOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED).map { state ->
                    open().also { id -> if (state != RunStatus.OPEN) ledger.markStatus(id, state) }
                }
            ledger.putOutput(output(ids.first()))
            clock.now = t0 + budget + IdempotencyPolicy.GRACE
            ledger.abandonExpiredRuns() shouldBe emptyList()
            // PostgreSQL timestamps have microsecond precision; no floating-point conversion may lose this edge.
            clock.now = clock.now.plusNanos(1000)
            ledger.abandonExpiredRuns().toSet() shouldBe ids.toSet()
            ids.forEach { id ->
                status(id) shouldBe RunStatus.ABANDONED
                transaction {
                    val row = Runs.selectAll().where { Runs.id eq id }.single()
                    row[Runs.endedAt]!!.toInstant() shouldBe clock.now
                    row[Runs.error].toString() shouldBe "{\"code\":\"run-abandoned\"}"
                }
            }
            outputs(ids.first()) shouldBe 1L // Existing immutable evidence survives; blob retention is separate.
            ledger.abandonExpiredRuns() shouldBe emptyList()
            counted.size shouldBe 3
            endings.toList() shouldBe
                List(3) { TerminalRun("release_order", RUN_KIND_RECIPE, RunStatus.ABANDONED, t0, clock.now) }
        }

        "the sweep uses batch then sync then configured budget, without expiring waiting or terminal runs" {
            val batch = open(batch = Duration.ofMinutes(5), sync = Duration.ofSeconds(1))
            val sync = open(sync = Duration.ofMinutes(3))
            val default = open()
            val long = open(batch = Duration.ofMillis(Long.MAX_VALUE))
            val protected =
                listOf(RunStatus.WAITING, RunStatus.CLOSED, RunStatus.FAILED, RunStatus.ABANDONED).associateWith {
                    open().also { id -> ledger.markStatus(id, it) }
                }
            clock.now = t0 + Duration.ofMinutes(6)
            ledger.abandonExpiredRuns() shouldBe listOf(sync)
            status(batch) shouldBe RunStatus.OPEN
            status(default) shouldBe RunStatus.OPEN
            clock.now = t0 + Duration.ofMinutes(8)
            ledger.abandonExpiredRuns() shouldBe listOf(batch)
            clock.now = t0 + Duration.ofDays(365)
            ledger.abandonExpiredRuns() shouldBe listOf(default)
            status(long) shouldBe RunStatus.OPEN
            protected.forEach { (state, id) -> status(id) shouldBe state }
            counted.size shouldBe 3
        }

        "an on_event run is abandoned by its sync budget plus grace, a batch run by its batch budget (D-192)" {
            fun opened(mode: String) =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            budgetSync = Duration.ofSeconds(60),
                            budgetBatch = Duration.ofMinutes(30),
                            mode = mode,
                        ),
                    ).runId
            val event = opened("on_event")
            val batch = opened("batch")
            transaction { Runs.selectAll().where { Runs.id eq event }.single()[Runs.mode] } shouldBe "on_event"
            clock.now = t0 + Duration.ofSeconds(60) + IdempotencyPolicy.GRACE
            ledger.abandonExpiredRuns() shouldBe emptyList()
            clock.now = clock.now.plusSeconds(1) // ~3 min after Open
            ledger.abandonExpiredRuns() shouldBe listOf(event)
            status(batch) shouldBe RunStatus.OPEN
            clock.now = t0 + Duration.ofMinutes(30) + IdempotencyPolicy.GRACE + Duration.ofSeconds(1)
            ledger.abandonExpiredRuns() shouldBe listOf(batch)
        }

        "⚑AU-S31-4 (review-273 F4): the deadline follows the mode — an on_event run may not proceed after budget_sync" {
            fun opened(mode: String?) =
                ledger
                    .claimRun(
                        RunOpen(
                            "release_order",
                            budgetSync = Duration.ofSeconds(60),
                            budgetBatch = Duration.ofMinutes(30),
                            mode = mode,
                        ),
                    ).runId
            val event = opened("on_event")
            val batch = opened("batch")
            val legacy = opened(null) // a pre-V10 row stays batch-first
            clock.now = t0 + Duration.ofSeconds(61)
            shouldThrow<org.tatrman.automation.api.AutomationException> { ledger.startEvaluation(event) }.code shouldBe
                org.tatrman.automation.api.ErrorCode.BUDGET
            ledger.startEvaluation(batch)
            ledger.startEvaluation(legacy)
            status(batch) shouldBe RunStatus.RUNNING
            status(legacy) shouldBe RunStatus.RUNNING
        }

        "each abandoned run is logged once with its id and reason; an idle sweep logs nothing" {
            ledger.abandonExpiredRuns() shouldBe emptyList()
            log.abandoned() shouldBe emptyList()
            val ids = List(3) { open("secret-key-$it") }
            clock.now = t0 + Duration.ofHours(1)
            ledger.abandonExpiredRuns().toSet() shouldBe ids.toSet()
            log.abandoned().sorted() shouldBe
                ids
                    .map {
                        "run abandoned: run=$it recipe=release_order reason=deadline dryRun=false started=$t0 writes=none"
                    }.sorted()
            ledger.abandonExpiredRuns() shouldBe emptyList()
            log.abandoned().size shouldBe 3
        }

        "a claim that frees a stale key logs the old run, not the new one" {
            val old = open("secret-key")
            clock.now = t0 + Duration.ofHours(1)
            val fresh = ledger.claimRun(RunOpen("new_recipe", idempotencyKey = "secret-key")) as Claim.Claimed
            fresh.abandoned shouldBe old
            log.abandoned() shouldBe
                listOf(
                    "run abandoned: run=$old recipe=release_order reason=key-reclaimed dryRun=false started=$t0 writes=none",
                )
        }

        "the agent name a caller sent with a Golem query is not logged" {
            val agent = "agent\nrun abandoned: run=forged"
            val id = ledger.claimRun(RunOpen("golem:$agent", kind = RUN_KIND_QUERY)).runId
            clock.now = t0 + Duration.ofHours(1)
            ledger.abandonExpiredRuns() shouldBe listOf(id)
            log.abandoned() shouldBe
                listOf("run abandoned: run=$id recipe=golem reason=deadline dryRun=false started=$t0 writes=none")
        }

        "the counter of abandoned runs has no agent name in its label, whichever way the run is abandoned" {
            val reader = InMemoryMetricReader.create()
            val metrics = SdkMeterProvider.builder().registerMetricReader(reader).build()
            val telemetry = AutomationTelemetry(OpenTelemetrySdk.builder().setMeterProvider(metrics).build())
            val counting = Ledger(budget, clock, abandoned = telemetry::abandoned)
            counting.claimRun(RunOpen("golem:first agent", kind = RUN_KIND_QUERY, idempotencyKey = "asked-again"))
            clock.now = t0 + Duration.ofHours(1)
            counting.claimRun(RunOpen("golem:second agent", kind = RUN_KIND_QUERY, idempotencyKey = "asked-again"))
            counting.claimRun(RunOpen("statement", kind = RUN_KIND_QUERY))
            counting.claimRun(RunOpen("release_order"))
            clock.now += Duration.ofHours(1)
            counting.abandonExpiredRuns().size shouldBe 3
            reader
                .collectAllMetrics()
                .single { it.name == AutomationTelemetry.ABANDONED_TOTAL }
                .longSumData.points
                .associate { it.attributes to it.value } shouldBe
                mapOf("golem" to 2L, "statement" to 1L, "release_order" to 1L)
                    .mapKeys { (recipe, _) -> Attributes.of(AutomationTelemetry.RECIPE, recipe) }
            metrics.close()
        }

        "an abandonment that does not commit logs nothing" {
            val id = open()
            clock.now = t0 + Duration.ofHours(1)
            transaction {
                exec(
                    """
                    CREATE FUNCTION automation.refuse_abandon() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'refused at commit'; END $$
                    """.trimIndent(),
                )
                exec(
                    """
                    CREATE CONSTRAINT TRIGGER refuse_abandon AFTER UPDATE ON automation.runs
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION automation.refuse_abandon()
                    """.trimIndent(),
                )
            }
            try {
                shouldThrow<java.sql.SQLException> { ledger.abandonExpiredRuns() }
                status(id) shouldBe RunStatus.OPEN
                log.abandoned() shouldBe emptyList()
            } finally {
                transaction { exec("DROP FUNCTION automation.refuse_abandon() CASCADE") }
            }
            ledger.abandonExpiredRuns() shouldBe listOf(id)
            log.abandoned().size shouldBe 1
        }

        "bounded concurrent sweepers partition expired rows, skip unexpired rows and count each commit once" {
            // An older, long-budget run must not consume a sweep's limit and starve the expired ones.
            val live = open(batch = Duration.ofDays(10))
            clock.now = t0 + Duration.ofSeconds(1)
            val ids = (1..7).map { open() }.toSet()
            clock.now = t0 + Duration.ofHours(1)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val jobs =
                    (1..4).map {
                        pool.submit<List<UUID>> {
                            start.await()
                            ledger.abandonExpiredRuns(2)
                        }
                    }
                start.countDown()
                val batches = jobs.map { it.get(10, TimeUnit.SECONDS) }
                batches.all { it.size <= 2 } shouldBe true
                val swept = batches.flatten() + ledger.abandonExpiredRuns(2)
                swept.size shouldBe 7
                swept.toSet() shouldBe ids
                counted.size shouldBe 7
                status(live) shouldBe RunStatus.OPEN
            } finally {
                pool.shutdownNow()
            }
        }

        "a locked close or waiting transition is skipped and never overwritten after it commits" {
            for (state in listOf(RunStatus.CLOSED, RunStatus.WAITING)) {
                val id = open()
                clock.now = clock.now + Duration.ofHours(1)
                val locked = CountDownLatch(1)
                val finish = CountDownLatch(1)
                val pool = Executors.newSingleThreadExecutor()
                try {
                    val changing =
                        pool.submit {
                            transaction {
                                // Hold the status update uncommitted while another pod sweeps its older snapshot.
                                ledger.markStatus(id, state)
                                locked.countDown()
                                check(finish.await(10, TimeUnit.SECONDS))
                            }
                        }
                    check(locked.await(10, TimeUnit.SECONDS))
                    ledger.abandonExpiredRuns() shouldBe emptyList()
                    finish.countDown()
                    changing.get(10, TimeUnit.SECONDS)
                    ledger.abandonExpiredRuns() shouldBe emptyList()
                    status(id) shouldBe state
                } finally {
                    finish.countDown()
                    pool.shutdownNow()
                }
            }
            counted shouldBe emptyList()
        }

        "a competing keyed reopen and sweep abandon the old run once and retain exactly one new holder" {
            val old = open("engine:1")
            clock.now = t0 + Duration.ofHours(1)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val claim =
                    pool.submit<Claim> {
                        start.await()
                        ledger.claimRun(RunOpen("release_order", idempotencyKey = "engine:1"))
                    }
                val sweep =
                    pool.submit<List<UUID>> {
                        start.await()
                        ledger.abandonExpiredRuns()
                    }
                start.countDown()
                val fresh = claim.get(10, TimeUnit.SECONDS).runId
                sweep.get(10, TimeUnit.SECONDS).all { it == old } shouldBe true
                fresh shouldNotBe old
                status(old) shouldBe RunStatus.ABANDONED
                status(fresh) shouldBe RunStatus.OPEN
                ledger.claimRun(RunOpen("release_order", idempotencyKey = "engine:1")) shouldBe
                    Claim.Running(fresh, RunStatus.OPEN, dryRun = false)
                counted.size shouldBe 1
                endings.toList() shouldBe
                    listOf(TerminalRun("release_order", RUN_KIND_RECIPE, RunStatus.ABANDONED, t0, clock.now))
            } finally {
                pool.shutdownNow()
            }
        }

        "a swept run frees its key and refuses late begin, output, decision and failure writes" {
            val old = open("engine:2")
            ledger.putOutput(output(old))
            clock.now = t0 + Duration.ofHours(1)
            ledger.abandonExpiredRuns() shouldBe listOf(old)
            val fresh = open("engine:2")
            fresh shouldNotBe old
            shouldThrow<IllegalRunTransition> { ledger.startEvaluation(old) }
            shouldThrow<IllegalRunTransition> { ledger.putOutput(output(old)) }
            shouldThrow<IllegalRunTransition> { ledger.putOutput(output(old, "late")) }
            shouldThrow<IllegalRunTransition> { ledger.completeEvaluation(old, result) }
            ledger.failActiveRun(old) shouldBe false
            endings.map { it.status } shouldBe listOf(RunStatus.ABANDONED)
            status(old) shouldBe RunStatus.ABANDONED
            status(fresh) shouldBe RunStatus.OPEN
            outputs(old) shouldBe 1L
            transaction { RunProtocol.selectAll().count() } shouldBe 0L
        }

        "stale-key replacement observes the old row and leaves the new claim active" {
            val old =
                ledger.claimRun(RunOpen("statement", kind = RUN_KIND_QUERY, idempotencyKey = "stale-key")).runId
            clock.now = t0.plusSeconds(3600)
            val fresh = ledger.claimRun(RunOpen("new_recipe", idempotencyKey = "stale-key")) as Claim.Claimed
            fresh.abandoned shouldBe old
            status(fresh.runId) shouldBe RunStatus.OPEN
            status(old) shouldBe RunStatus.ABANDONED
            ledger.abandonExpiredRuns() shouldBe emptyList()
            counted.toList() shouldBe listOf("statement")
            endings.toList() shouldBe
                listOf(TerminalRun("statement", RUN_KIND_QUERY, RunStatus.ABANDONED, t0, clock.now))
        }

        "the first concurrent failure commits once and a retry can claim a new run under the same key" {
            val first = open("failing-key")
            clock.now = t0.plusSeconds(5)
            val pool = Executors.newFixedThreadPool(4)
            try {
                val reports = List(8) { pool.submit<Boolean> { ledger.failActiveRun(first, protocol = true) } }
                reports.count { it.get(10, TimeUnit.SECONDS) } shouldBe 1
                val fresh = open("failing-key")
                fresh shouldNotBe first
                status(first) shouldBe RunStatus.FAILED
                status(fresh) shouldBe RunStatus.OPEN
                counted.toList() shouldBe emptyList()
                endings.toList() shouldBe
                    listOf(TerminalRun("release_order", RUN_KIND_RECIPE, RunStatus.FAILED, t0, clock.now))
            } finally {
                pool.shutdownNow()
            }
        }

        "outputs refuse terminal, waiting, sealed and nested writes, retaining the existing immutable row" {
            for (state in listOf(RunStatus.CLOSED, RunStatus.FAILED, RunStatus.ABANDONED, RunStatus.WAITING)) {
                val id = open()
                ledger.putOutput(output(id))
                ledger.markStatus(id, state)
                shouldThrow<IllegalRunTransition> { ledger.putOutput(output(id)) }
                shouldThrow<IllegalRunTransition> { ledger.putOutput(output(id, "late")) }
                outputs(id) shouldBe 1L
            }
            val sealed = open()
            ledger.sealProtocol(sealed)
            shouldThrow<ProtocolSealed> { ledger.putOutput(output(sealed)) }
            outputs(sealed) shouldBe 0L
            val nested = open()
            shouldThrow<IllegalStateException> { transaction { ledger.putOutput(output(nested)) } }
            outputs(nested) shouldBe 0L
            shouldThrow<IllegalStateException> { transaction { ledger.abandonExpiredRuns() } }
            shouldThrow<IllegalArgumentException> { ledger.abandonExpiredRuns(0) }
            shouldThrow<IllegalArgumentException> { ledger.abandonExpiredRuns(1001) }
        }

        "concurrent identical output publishers share one immutable row through READ COMMITTED locking" {
            for (state in listOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED)) {
                val id = open()
                if (state != RunStatus.OPEN) ledger.markStatus(id, state)
                val start = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(4)
                try {
                    val jobs =
                        (1..8).map {
                            pool.submit {
                                start.await()
                                ledger.putOutput(output(id))
                            }
                        }
                    start.countDown()
                    jobs.forEach { it.get(10, TimeUnit.SECONDS) }
                    outputs(id) shouldBe 1L
                } finally {
                    pool.shutdownNow()
                }
            }
        }
    })
