// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.MutableClock
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.VerdictSummary
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The ledger over a real Postgres: D-46's claim (replay · wait · free · abandon past budget + 2 min), D-97's
 * waiting run that the clock never abandons, the claim race on one fresh key, the status machine, and the
 * INSERT-only, sealed-at-close protocol (D-110).
 */
class LedgerSpec :
    StringSpec({
        LedgerTestDb.ready()
        val t0 = Instant.parse("2026-10-18T10:00:00Z")
        val clock = MutableClock(t0)
        val budget = Duration.ofMinutes(30)
        val abandonedRecipes = mutableListOf<String>()
        val ledger = Ledger(defaultBudget = budget, clock = clock, abandoned = { abandonedRecipes += it.recipe })

        beforeEach {
            LedgerTestDb.reset()
            clock.now = t0
            abandonedRecipes.clear()
        }

        fun open(key: String?) = RunOpen(recipe = "release_order", program = "nightly", idempotencyKey = key)

        fun statusOf(runId: UUID): String =
            transaction { Runs.select(Runs.status).where { Runs.id eq runId }.single()[Runs.status] }

        fun decisionOf(id: UUID) =
            transaction {
                RunProtocol
                    .selectAll()
                    .where {
                        (RunProtocol.run eq id) and (RunProtocol.section eq ProtocolSection.DECISION.wire)
                    }.orderBy(RunProtocol.seq)
                    .map { it[RunProtocol.payload] }
            }

        "evaluation begin is idempotent under races and never regresses completed evidence" {
            val id = ledger.claimRun(open("begin")).runId
            val pool = Executors.newFixedThreadPool(4)
            try {
                val jobs = (1..8).map { pool.submit { ledger.startEvaluation(id) } }
                jobs.forEach { it.get(10, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            statusOf(id) shouldBe "running"
            val result = EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList())
            ledger.completeEvaluation(id, result)
            ledger.startEvaluation(id)
            statusOf(id) shouldBe "evaluated"
            decisionOf(id) shouldBe listOf(Json.encodeToJsonElement(result))
            transaction { Runs.selectAll().where { Runs.id eq id }.single()[Runs.endedAt] } shouldBe null
        }

        "evaluation begin refuses terminal, waiting, sealed, missing and nested transaction handles" {
            for (state in listOf(RunStatus.CLOSED, RunStatus.FAILED, RunStatus.ABANDONED, RunStatus.WAITING)) {
                val id = ledger.claimRun(open("begin-${state.wire}")).runId
                ledger.markStatus(id, state)
                shouldThrow<IllegalRunTransition> { ledger.startEvaluation(id) }
                statusOf(id) shouldBe state.wire
                decisionOf(id) shouldBe emptyList()
            }
            val sealed = ledger.claimRun(open("begin-sealed")).runId
            ledger.sealProtocol(sealed)
            shouldThrow<ProtocolSealed> { ledger.startEvaluation(sealed) }
            statusOf(sealed) shouldBe "open"
            shouldThrow<NoSuchRun> { ledger.startEvaluation(UUID.randomUUID()) }
            val nested = ledger.claimRun(open("begin-nested")).runId
            shouldThrow<IllegalStateException> { transaction { ledger.startEvaluation(nested) } }
            statusOf(nested) shouldBe "open"
        }

        "evaluation records its immutable summary and guards atomically with status, accepting only identical retries" {
            val id = ledger.claimRun(open("evaluation")).runId
            val payload =
                kotlinx.serialization.json.Json.parseToJsonElement(
                    """{"verdict":{"routes":{"release":{"rowCount":2,"ref":"staged","detail":{"lines":"detail-ref"}}},"none":1},
                    "guards":[{"code":"duplicate-key","island":"candidates","status":"passed"}],"mode":"exclusive"}""",
                )
            val result = Json.decodeFromJsonElement<EvaluationResult>(payload)
            ledger.completeEvaluation(id, result)
            ledger.completeEvaluation(id, result)
            statusOf(id) shouldBe "evaluated"
            transaction {
                val entries =
                    RunProtocol
                        .selectAll()
                        .where {
                            (RunProtocol.run eq id) and (RunProtocol.section eq ProtocolSection.DECISION.wire)
                        }.toList()
                entries.size shouldBe 1
                entries.single()[RunProtocol.payload] shouldBe payload
                entries.single()[RunProtocol.seq] shouldBe 1
                Runs.selectAll().where { Runs.id eq id }.single()[Runs.endedAt] shouldBe null
            }
            shouldThrow<IllegalStateException> {
                ledger.completeEvaluation(id, EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()))
            }
            statusOf(id) shouldBe "evaluated"
            decisionOf(id) shouldBe listOf(payload)
        }

        "late evaluation cannot replace terminal or waiting status or append to a sealed protocol" {
            for (state in listOf(RunStatus.CLOSED, RunStatus.FAILED, RunStatus.ABANDONED, RunStatus.WAITING)) {
                val id = ledger.claimRun(open(null)).runId
                ledger.markStatus(id, state)
                shouldThrow<IllegalRunTransition> {
                    ledger.completeEvaluation(id, EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()))
                }
                statusOf(id) shouldBe state.wire
                decisionOf(id) shouldBe emptyList()
            }
            val id = ledger.claimRun(open(null)).runId
            ledger.sealProtocol(id)
            shouldThrow<ProtocolSealed> {
                ledger.completeEvaluation(id, EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()))
            }
            statusOf(id) shouldBe "open"
            decisionOf(id) shouldBe emptyList()
            shouldThrow<NoSuchRun> {
                ledger.completeEvaluation(
                    UUID.randomUUID(),
                    EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList()),
                )
            }
        }

        "concurrent identical evaluation commits publish one decision" {
            val id = ledger.claimRun(open(null)).runId
            ledger.markStatus(id, RunStatus.RUNNING)
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val result = EvaluationResult(VerdictSummary(emptyMap(), 0), emptyList())
            val payload = Json.encodeToJsonElement(result)
            try {
                val futures =
                    (1..2).map {
                        pool.submit {
                            start.await()
                            ledger.completeEvaluation(id, result)
                        }
                    }
                start.countDown()
                futures.forEach { it.get(10, TimeUnit.SECONDS) }
                statusOf(id) shouldBe "evaluated"
                decisionOf(id) shouldBe listOf(payload)
            } finally {
                pool.shutdownNow()
            }
        }

        "executor failures are conditional, idempotent and free the key without replacing terminal or waiting rows" {
            val id = ledger.claimRun(open("failed-executor")).runId
            val error = JsonObject(mapOf("code" to JsonPrimitive("door-refused")))
            ledger.failActiveRun(id, error) shouldBe true
            ledger.failActiveRun(id) shouldBe false
            statusOf(id) shouldBe "failed"
            transaction {
                val row = Runs.selectAll().where { Runs.id eq id }.single()
                row[Runs.error] shouldBe error
                row[Runs.endedAt]!!.toInstant() shouldBe t0
            }
            ledger.claimRun(open("failed-executor")).runId shouldNotBe id
            for (status in listOf(RunStatus.RUNNING, RunStatus.EVALUATED)) {
                val active = ledger.claimRun(open(null)).runId
                ledger.markStatus(active, status)
                ledger.failActiveRun(active) shouldBe true
                statusOf(active) shouldBe "failed"
            }
            for (status in listOf(RunStatus.CLOSED, RunStatus.ABANDONED, RunStatus.WAITING)) {
                val protected = ledger.claimRun(open(null)).runId
                ledger.markStatus(protected, status)
                ledger.failActiveRun(protected) shouldBe false
                statusOf(protected) shouldBe status.wire
            }
            ledger.failActiveRun(UUID.randomUUID()) shouldBe false
        }

        "S2.8: a preview refusal's detail is stored with the failed run and written into its protocol once" {
            val id = ledger.claimRun(open("failed-preview")).runId
            val detail =
                JsonObject(
                    mapOf(
                        "wiring" to JsonPrimitive("#1:way.hold->release"),
                        "action" to JsonPrimitive("release"),
                        "kind" to JsonPrimitive("expression"),
                        "expression" to JsonPrimitive("order"),
                        "cause" to JsonPrimitive("TTRP-EXP-001"),
                    ),
                )
            val refusal =
                org.tatrman.automation.api.AutomationException(
                    org.tatrman.automation.api.ErrorCode.PREVIEW_UNSUPPORTED,
                    "unsupported action expression",
                    detail,
                )
            ledger.failExecution(id, refusal)
            ledger.failExecution(id, refusal)
            statusOf(id) shouldBe "failed"
            val error = JsonObject(mapOf("code" to JsonPrimitive("preview-unsupported"), "detail" to detail))
            transaction {
                Runs.selectAll().where { Runs.id eq id }.single()[Runs.error] shouldBe error
                RunProtocol
                    .selectAll()
                    .where { (RunProtocol.run eq id) and (RunProtocol.section eq "automation") }
                    .map { it[RunProtocol.payload] } shouldBe
                    listOf(
                        JsonObject(
                            mapOf(
                                "event" to JsonPrimitive("failed"),
                                "status" to JsonPrimitive("failed"),
                                "error" to error,
                            ),
                        ),
                    )
            }
            // Every other failure keeps the code-only record and writes no protocol entry.
            val other = ledger.claimRun(open("failed-other")).runId
            ledger.failExecution(
                other,
                org.tatrman.automation.api.AutomationException(
                    org.tatrman.automation.api.ErrorCode.DOOR_REFUSED,
                    "refused",
                    JsonObject(mapOf("reason" to JsonPrimitive("x"))),
                ),
            )
            transaction {
                Runs.selectAll().where { Runs.id eq other }.single()[Runs.error] shouldBe
                    JsonObject(mapOf("code" to JsonPrimitive("door-refused")))
                RunProtocol.selectAll().where { RunProtocol.run eq other }.count() shouldBe 0L
            }
        }

        "opening policy evidence is atomic with the claim and never duplicated on a retry" {
            val evidence = JsonObject(mapOf("approvals" to JsonPrimitive("development-off")))
            val input =
                RunOpen(
                    recipe = "r",
                    program = "p",
                    deployment = "d",
                    bundle = "pinned-bundle",
                    fpText = "text",
                    fpValues = "values",
                    fpProgram = "program",
                    fpDeployment = "deployment",
                    modelFp = "model",
                    asOf = t0,
                    author = "author",
                    caller = "caller",
                    runAs = "decider",
                    dryRun = true,
                    budgetSync = Duration.ofSeconds(5),
                    budgetBatch = budget,
                    idempotencyKey = "recorded-open",
                    openingProtocol = evidence,
                )
            val id = ledger.claimRun(input).runId
            ledger.claimRun(input) shouldBe Claim.Running(id, RunStatus.OPEN, dryRun = true)
            val record = ledger.findRun(id)!!
            record.open shouldBe input.copy(openingProtocol = null)
            record.status shouldBe RunStatus.OPEN
            record.protocolRef shouldBe null
            ledger.findRun(UUID.randomUUID()) shouldBe null
            transaction {
                val entries = RunProtocol.selectAll().where { RunProtocol.run eq id }.toList()
                entries.size shouldBe 1
                entries.single()[RunProtocol.payload] shouldBe evidence
                entries.single()[RunProtocol.seq] shouldBe 1
            }
            ledger.appendProtocol(id, ProtocolSection.AUTOMATION, JsonObject(emptyMap())) shouldBe 2
        }

        "staged outputs journal their exact Arrow metadata once and refuse changed content" {
            val run = ledger.claimRun(open(null)).runId
            val output = RunOutput(run, "shortfall", "rows", 2, 1024, "runs/$run/shortfall.rows.arrow", "sha256:abc")
            ledger.putOutput(output)
            ledger.putOutput(output)
            transaction {
                val rows = RunOutputs.selectAll().where { RunOutputs.run eq run }.toList()
                rows.size shouldBe 1
                rows.single()[RunOutputs.rows] shouldBe 2L
                rows.single()[RunOutputs.sha256] shouldBe "sha256:abc"
                rows.single()[RunOutputs.releasedAt] shouldBe null
            }
            shouldThrow<IllegalStateException> { ledger.putOutput(output.copy(sha256 = "sha256:changed")) }
            shouldThrow<NoSuchRun> { ledger.putOutput(output.copy(run = UUID.randomUUID())) }
        }

        "without a key every claim opens a new run" {
            val a = ledger.claimRun(open(null))
            val b = ledger.claimRun(open(null))
            a.shouldBeInstanceOf<Claim.Claimed>()
            b.shouldBeInstanceOf<Claim.Claimed>()
            a.runId shouldNotBe b.runId
            statusOf(a.runId) shouldBe "open"
        }

        "a live run is waited on; a closed one is replayed" {
            val first = ledger.claimRun(open("k-1")).shouldBeInstanceOf<Claim.Claimed>()
            ledger.claimRun(open("k-1")) shouldBe Claim.Running(first.runId, RunStatus.OPEN, dryRun = false)
            ledger.markStatus(first.runId, RunStatus.RUNNING)
            ledger.claimRun(open("k-1")) shouldBe Claim.Running(first.runId, RunStatus.RUNNING, dryRun = false)
            ledger.markStatus(first.runId, RunStatus.CLOSED)
            clock.now = t0 + Duration.ofDays(30)
            ledger.claimRun(open("k-1")) shouldBe Claim.Replay(first.runId, dryRun = false)
        }

        "a failed run frees its key: the next claim opens beside it, and the failed one stays failed" {
            val first = ledger.claimRun(open("k-2")).runId
            ledger.markStatus(first, RunStatus.FAILED, JsonObject(mapOf("code" to JsonPrimitive("door-refused"))))
            val second = ledger.claimRun(open("k-2")).shouldBeInstanceOf<Claim.Claimed>()
            second.runId shouldNotBe first
            second.abandoned shouldBe null
            statusOf(first) shouldBe "failed"
        }

        "a live run past its budget + 2 min is abandoned, and the claim opens anew" {
            val first = ledger.claimRun(open("k-3")).runId
            ledger.markStatus(first, RunStatus.RUNNING)
            clock.now = t0 + budget + IdempotencyPolicy.GRACE
            ledger.claimRun(open("k-3")) shouldBe Claim.Running(first, RunStatus.RUNNING, dryRun = false)
            clock.now = clock.now + Duration.ofSeconds(1)
            val second = ledger.claimRun(open("k-3")).shouldBeInstanceOf<Claim.Claimed>()
            second.abandoned shouldBe first
            statusOf(first) shouldBe "abandoned"
            ledger.countAbandoned() shouldBe 1L
            abandonedRecipes shouldContainExactly listOf("release_order")
            transaction { Runs.selectAll().where { Runs.id eq first }.single()[Runs.endedAt] }.shouldNotBeNull()
        }

        "a run's own batch budget overrides the default" {
            val first = ledger.claimRun(open("k-4").copy(budgetBatch = Duration.ofMinutes(5))).runId
            clock.now = t0 + Duration.ofMinutes(8)
            ledger.claimRun(open("k-4")).shouldBeInstanceOf<Claim.Claimed>().abandoned shouldBe first
        }

        "a waiting run is never abandoned by the clock (D-97)" {
            val first = ledger.claimRun(open("k-5")).runId
            ledger.markStatus(first, RunStatus.WAITING)
            clock.now = t0 + Duration.ofDays(365)
            ledger.claimRun(open("k-5")) shouldBe Claim.Running(first, RunStatus.WAITING, dryRun = false)
            statusOf(first) shouldBe "waiting"
        }

        "eight claims of one fresh key race: exactly one opens, the other seven wait on it" {
            val pool = Executors.newFixedThreadPool(8)
            val start = CountDownLatch(1)
            val futures =
                (1..8).map {
                    pool.submit<Claim> {
                        start.await()
                        ledger.claimRun(open("k-race"))
                    }
                }
            start.countDown()
            val claims = futures.map { it.get(60, TimeUnit.SECONDS) }
            pool.shutdown()
            val claimed = claims.filterIsInstance<Claim.Claimed>()
            claimed.size shouldBe 1
            claims.filterIsInstance<Claim.Running>().map { it.runId }.toSet() shouldBe setOf(claimed.single().runId)
            transaction { Runs.selectAll().where { Runs.idempotencyKey eq "k-race" }.count() } shouldBe 1L
        }

        "the status machine: a terminal status stamps ended_at; an illegal move and an unknown run are refused" {
            val run = ledger.claimRun(open(null)).runId
            ledger.markStatus(run, RunStatus.WAITING)
            shouldThrow<IllegalRunTransition> { ledger.markStatus(run, RunStatus.ABANDONED) }
            shouldThrow<IllegalRunTransition> { ledger.markStatus(run, RunStatus.RUNNING) }
            ledger.markStatus(run, RunStatus.CLOSED)
            transaction { Runs.selectAll().where { Runs.id eq run }.single()[Runs.endedAt] }.shouldNotBeNull()
            shouldThrow<IllegalRunTransition> { ledger.markStatus(run, RunStatus.FAILED) }
            shouldThrow<NoSuchRun> { ledger.markStatus(UUID.randomUUID(), RunStatus.RUNNING) }
        }

        "the protocol numbers each section's entries from 1, and refuses every append once sealed (D-110)" {
            val run = ledger.claimRun(open(null)).runId
            ledger.appendProtocol(
                run,
                ProtocolSection.AUTOMATION,
                JsonObject(
                    mapOf(
                        "recipe" to JsonPrimitive("release_order"),
                    ),
                ),
            ) shouldBe
                1
            ledger.appendProtocol(run, ProtocolSection.ISLANDS, JsonObject(emptyMap())) shouldBe 1
            ledger.appendProtocol(run, ProtocolSection.ISLANDS, JsonObject(emptyMap())) shouldBe 2
            ledger.sealProtocol(run) shouldBe 2
            shouldThrow<ProtocolSealed> { ledger.appendProtocol(run, ProtocolSection.ACTIONS, JsonObject(emptyMap())) }
            shouldThrow<NoSuchRun> {
                ledger.appendProtocol(
                    UUID.randomUUID(),
                    ProtocolSection.ACTIONS,
                    JsonObject(emptyMap()),
                )
            }
        }

        "the claim and the append refuse a caller's transaction: their retry and isolation need their own" {
            val run = ledger.claimRun(open(null)).runId
            shouldThrow<IllegalStateException> { transaction { ledger.claimRun(open("k-6")) } }.message shouldContain
                "claimRun"
            shouldThrow<IllegalStateException> {
                transaction { ledger.appendProtocol(run, ProtocolSection.SIGNALS, JsonObject(emptyMap())) }
            }.message shouldContain "appendProtocol"
            transaction { Runs.selectAll().where { Runs.idempotencyKey eq "k-6" }.count() } shouldBe 0L
        }

        "concurrent appends to one section number without a gap or a clash" {
            val run = ledger.claimRun(open(null)).runId
            val pool = Executors.newFixedThreadPool(6)
            val start = CountDownLatch(1)
            val futures =
                (1..12).map { i ->
                    pool.submit<Int> {
                        start.await()
                        ledger.appendProtocol(run, ProtocolSection.SIGNALS, JsonObject(mapOf("i" to JsonPrimitive(i))))
                    }
                }
            start.countDown()
            futures.map { it.get(60, TimeUnit.SECONDS) }.sorted() shouldContainExactly (1..12).toList()
            pool.shutdown()
            transaction {
                RunProtocol
                    .select(RunProtocol.seq)
                    .where { (RunProtocol.run eq run) and (RunProtocol.section eq "signals") }
                    .orderBy(RunProtocol.seq, SortOrder.ASC)
                    .map { it[RunProtocol.seq] }
            } shouldContainExactly (1..12).toList()
        }
    })
