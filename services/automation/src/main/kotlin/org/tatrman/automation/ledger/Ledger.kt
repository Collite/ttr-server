// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.GuardResult
import org.tatrman.automation.runner.LocatedGuardRefusal
import org.tatrman.automation.runner.RouteHistoryAvailability
import org.tatrman.automation.runner.RunProgress
import org.tatrman.automation.runner.RunFingerprints
import org.tatrman.automation.runner.RunBatch
import org.tatrman.automation.runner.CloseResult
import org.tatrman.automation.runner.guardResultOrder
import org.tatrman.automation.apply.*
import org.tatrman.automation.apply.ApplyRow.Companion.DECIDED
import org.tatrman.automation.apply.ApplyRow.Companion.HISTORY_AT
import org.tatrman.automation.apply.ApplyRow.Companion.HISTORY_OUTCOME
import org.tatrman.automation.writer.RowIdentity
import org.tatrman.automation.writer.Settlement
import org.slf4j.LoggerFactory
import org.tatrman.automation.writer.RowOutcome
import org.tatrman.automation.protocol.IslandExecution
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.protocol.ProtocolEntry
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The nine sections of a protocol/v1 document (AU contracts §5; D-70). */
enum class ProtocolSection(
    val wire: String,
) {
    AUTOMATION("automation"),
    ISLANDS("islands"),
    DECISION("decision"),
    ACTIONS("actions"),
    WRITES("writes"),
    PEOPLE("people"),
    TURNS("turns"),
    SIGNALS("signals"),
    RECEIPTS("receipts"),
}

/** What opening a run records (AU contracts §2 `runs`). The fingerprints are the approved-against set (D-60). */
data class RunOpen(
    val recipe: String,
    val program: String? = null,
    val deployment: String? = null,
    val bundle: String? = null,
    val fpText: String? = null,
    val fpValues: String? = null,
    val fpProgram: String? = null,
    val fpDeployment: String? = null,
    val modelFp: String? = null,
    val port: JsonElement = JsonObject(emptyMap()),
    val asOf: Instant? = null,
    val author: String? = null,
    val runAs: String? = null,
    val caller: String? = null,
    val origin: String? = null,
    val dryRun: Boolean = false,
    val governed: Boolean = true,
    val idempotencyKey: String? = null,
    val replayOf: UUID? = null,
    val budgetSync: Duration? = null,
    val budgetBatch: Duration? = null,
    /** The program's `mode` (`batch · on_event · windowed`); `on_event` clocks the run by [budgetSync] (D-192). */
    val mode: String? = null,
    /** `recipe · query · perform` (S3.1). */
    val kind: String = RUN_KIND_RECIPE,
    /** Written in the same transaction as a new claim; never appended again for a replay/live handle. */
    val openingProtocol: JsonElement? = null,
    /** Verified JWT subject; never infer this from the caller's display principal. Legacy rows stay null. */
    val callerSubject: String? = null,
    /** S3.2 (D-150/D-159): the six engine-run columns; null on a run the engine did not open. */
    val engine: EngineColumns? = null,
    /** S3.2: the `people` entry of an answer run (asserted vs verified, D-159), written with the claim. */
    val identityProtocol: JsonElement? = null,
)

/** The ledger columns of an engine run (V11). [assertedPerson] = `answeredBy`; [personVerified] null = none asserted. */
data class EngineColumns(
    val instanceId: String,
    val businessKey: String,
    val deploymentId: String,
    val taskId: String?,
    val assertedPerson: String?,
    val personVerified: Boolean?,
)

const val RUN_KIND_RECIPE = "recipe"
const val RUN_KIND_QUERY = "query"
const val RUN_KIND_PERFORM = "perform"

/**
 * S3.5 (D-230, ⚑AU-S35-1): an engine answer run — it decides the answered key's held rows of the instance's waiting run
 * at Open and is closed there; it evaluates nothing and has no batch of its own.
 */
const val RUN_KIND_ANSWER = "answer"
const val RUN_KIND_IMPORT = "import"

/** A run of `POST /automation/requests`; the workflow engine takes it through its steps. */
const val RUN_KIND_WORKFLOW = "workflow"

internal data class OfflineRunImport(
    val recipe: String,
    val program: String,
    val deployment: String,
    val deploymentIdentity: String,
    val bundle: String,
    val uploaderSubject: String,
    val uploaderPrincipal: String,
    val externalId: String,
    val asOf: Instant,
    val digest: String,
    val evidence: JsonObject,
)

/** S3.5 (contract 4): `evaluate`, a part read or `close` of an answer run — `409 close-not-ready · answer-run`. */
fun answerRun(runId: UUID): org.tatrman.automation.api.AutomationException =
    org.tatrman.automation.api.AutomationException(
        org.tatrman.automation.api.ErrorCode.CLOSE_NOT_READY,
        "run $runId is an answer run: it decided at Open and has nothing to evaluate, read or close",
        JsonObject(mapOf("reason" to JsonPrimitive("answer-run"))),
    )

/** One row of `GET /automation/runs` (S3.1 T4). [subject] is the recipe, the query's subject or the action. */
data class RunListing(
    val id: UUID,
    val kind: String,
    val subject: String,
    val program: String?,
    val deployment: String?,
    val status: RunStatus,
    val origin: String?,
    val dryRun: Boolean,
    val startedAt: Instant,
    val endedAt: Instant?,
    val protocolRef: String,
    val error: String?,
)

/** A persisted run handle. The caller's token and execution resources never enter the ledger. */
data class RunRecord(
    val id: UUID,
    val open: RunOpen,
    val status: RunStatus,
    val protocolRef: String?,
)

/** A staged output (`run_outputs`). */
data class RunOutput(
    val run: UUID,
    val island: String,
    val port: String,
    val rows: Long,
    val bytes: Long,
    val path: String?,
    val sha256: String?,
)

class NoSuchRun(
    val runId: UUID,
) : RuntimeException("no run `$runId`")

class NoRunBatch(
    val runId: UUID,
) : RuntimeException("run has no batch")

class IllegalRunTransition(
    val runId: UUID,
    val from: RunStatus,
    val to: RunStatus,
) : RuntimeException("run `$runId` cannot move from ${from.wire} to ${to.wire}")

/** The run is wet (`auto`): its close applies the batch first (S2.2), so the preview close does not take it. */
class WetRunClose(
    val runId: UUID,
) : RuntimeException("run $runId is an auto run")

class ProtocolSealed(
    val runId: UUID,
) : RuntimeException("the protocol of run `$runId` is sealed (D-110)")

/** S2.3: the run's batch holds no row of this group. */
class NoHeldGroup(
    val runId: UUID,
    val group: JsonObject,
) : RuntimeException("run `$runId` holds no group $group")

/** S2.3: what a held-group decision reads (see [Ledger.heldGroup]). */
data class HeldGroup(
    val run: UUID,
    val batch: UUID,
    val status: RunStatus,
    val batchState: String,
    val names: RunNames,
    val fingerprints: RunFingerprints,
    val rows: List<ApplyRow>,
    val statuses: List<BatchRowStatus>,
    val actions: List<DryRunAction>,
    val budget: Duration,
    /** D-202 (F2), review-293 F8, D-206: what earlier wet runs of the program settled over this run's window. */
    val settlement: Settlement = Settlement(),
)

/** S2.3: what a revert reads (see [Ledger.revertState]). */
data class RevertState(
    val run: UUID,
    val batch: UUID,
    val names: RunNames,
    val plan: RunBatchPlan,
    val actions: List<DryRunAction>,
    /** A revert batch an interrupted attempt already journaled. */
    val rev: RunBatchPlan?,
    val budget: Duration,
)

/** S2.3: the names a run pinned at Open — what a deferred apply re-resolves and D-99 compares. */
data class RunNames(
    val recipe: String,
    val program: String?,
    val deployment: String?,
    val bundle: String?,
    val runAs: String?,
)

/** S2.3: one decision's answer (the dev routes' `{ batch, group, applied | discarded }`). */
data class HeldDecision(
    val batch: String,
    val group: JsonObject,
    val decision: String,
    val applied: Int,
    val discarded: Int,
    val runStatus: String,
    /** S3.5: the group's rows `failed`, and those still `staged` (no known outcome). */
    val failed: Int = 0,
    val unknown: Int = 0,
    /** S3.5: the group was decided before; this is its recorded decision, nothing was applied again. */
    val replayed: Boolean = false,
    /** review-354 F4: who made the (recorded) decision. */
    val by: String? = null,
)

/**
 * The ledger (AU contracts §2) — every write the service makes to schema `automation`. The operations the
 * later stages need are named here with their signatures, so the API shape is fixed from S0.1; the ones a
 * later stage implements are `TODO("S<n.m>")`.
 *
 * Each operation is one Exposed transaction on the default database (the one [shared.libs.db.common.
 * DatabaseConnection] connected). [defaultBudget] is the batch budget a run without its own is held to
 * (`automation.budgets.batchDefault`). [abandoned] counts each run the clock or a claim abandons
 * (`automation_abandoned_total`, §10).
 *
 * Claim, evaluation begin/completion, output publication, abandonment sweep and protocol append require an
 * outermost transaction: inside a caller's `transaction {}` Exposed would join the outer one, and their retry
 * and isolation — what makes them correct under concurrency — would silently not apply. They refuse to run
 * there ([IllegalStateException]).
 */
class Ledger(
    private val defaultBudget: Duration,
    private val clock: Clock = Clock.systemUTC(),
    private val protocolHistory: Duration = Duration.ofDays(400),
    private val terminalRun: (TerminalRun) -> Unit = {},
    private val abandoned: (TerminalRun) -> Unit = {},
) {
    private val log = LoggerFactory.getLogger(Ledger::class.java)

    private data class RunTransition<out T>(
        val result: T,
        val terminal: TerminalRun? = null,
    )

    private val terminalColumns = listOf(Runs.id, Runs.recipe, Runs.kind, Runs.status, Runs.startedAt, Runs.endedAt)

    private fun ResultRow.toTerminalRun() =
        TerminalRun(
            this[Runs.recipe],
            this[Runs.kind],
            RunStatus.of(this[Runs.status]),
            this[Runs.startedAt].toInstant(),
            checkNotNull(this[Runs.endedAt]).toInstant(),
        )

    /** A run the clock or a new claim ended. [writes] is the final entry sealed for it, null when none was. */
    private data class AbandonedRun(
        val id: UUID,
        val run: TerminalRun,
        val dryRun: Boolean,
        val writes: JsonObject?,
    )

    /**
     * After the commit only: a rolled-back or retried abandonment must not show up. The log line carries counts and
     * names, never a row's values, the idempotency key or the caller.
     */
    private fun observeAbandoned(
        abandonedRun: AbandonedRun,
        reason: String,
    ) {
        val (id, run, dryRun, writes) = abandonedRun
        val counts = writes?.let { w -> LOGGED_WRITES.joinToString(" ") { "$it=${w[it] ?: 0}" } } ?: "writes=none"
        log.info(
            "run abandoned: run={} recipe={} reason={} dryRun={} started={} {}",
            id,
            run.recipeLabel,
            reason,
            dryRun,
            run.startedAt,
            counts,
        )
        observeTerminal(run)
        abandoned(run)
    }

    private fun <T> RunTransition<T>.observeAfterCommit(): T {
        terminal?.let(::observeTerminal)
        return result
    }

    private fun observeTerminal(run: TerminalRun) {
        try {
            terminalRun(run)
        } catch (_: Exception) {
            log.warn("could not observe committed run completion")
        }
    }

    /**
     * Opens a run, or answers the key's existing one (D-46). Without a key every call opens a run.
     *
     * Two claims of one fresh key race on the partial unique index `runs_idempotency_key_claimed`: the loser's
     * INSERT fails, Exposed retries the whole block in a new transaction, and the retry reads the winner as
     * the key's holder. Hence [CLAIM_ATTEMPTS] — one try plus the retry a race needs, plus one spare. A retry
     * needs a transaction of its own, so the claim never runs inside another.
     */
    fun claimRun(open: RunOpen): Claim {
        outermost("claimRun")
        var abandonedRun: AbandonedRun? = null
        val claim =
            // ✅R280-A: a wet watermark open reads after its program lock, so it must see what committed before it.
            // So must a claim that abandons the key's stale run: it counts that run's rows after taking its lock.
            transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                maxAttempts = CLAIM_ATTEMPTS
                abandonedRun = null
                // review-280 N1: the program lock before the key's holder read — a same-key retry then sees its winner.
                Watermark.lockProgram(open)
                val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                val key =
                    open.idempotencyKey ?: return@transaction run {
                        Watermark.guardOpen(open)
                        Claim.Claimed(insertRun(open, now), startedAt = now)
                    }
                val row =
                    Runs
                        .selectAll()
                        .where { (Runs.idempotencyKey eq key) and (Runs.status notInList FREE_STATUSES) }
                        .forUpdate()
                        .firstOrNull()
                val holder =
                    row?.let {
                        KeyHolder(
                            runId = it[Runs.id],
                            status = RunStatus.of(it[Runs.status]),
                            startedAt = it[Runs.startedAt].toInstant(),
                            budget = runBudget(it[Runs.mode], it[Runs.budgetSync], it[Runs.budgetBatch], defaultBudget),
                            dryRun = it[Runs.dryRun],
                        )
                    }
                when (val decision = IdempotencyPolicy.decide(holder, now)) {
                    ClaimDecision.Open -> {
                        Watermark.guardOpen(open)
                        Claim.Claimed(insertRun(open, now), startedAt = now)
                    }
                    // D-195 (D): a replay and a live handle answer the dryRun the holder's row stored, like a new claim.
                    is ClaimDecision.Replay -> Claim.Replay(decision.runId, dryRun = decision.dryRun)
                    is ClaimDecision.Wait -> Claim.Running(decision.runId, decision.status, dryRun = decision.dryRun)
                    is ClaimDecision.AbandonThenOpen -> {
                        abandonedRun = abandonLocked(listOf(decision.runId), now).getValue(decision.runId)
                        // After the abandon, in this transaction: the key's own stale run no longer holds the window.
                        Watermark.guardOpen(open)
                        Claim.Claimed(insertRun(open, now), abandoned = decision.runId, startedAt = now)
                    }
                }
            }
        abandonedRun?.let { observeAbandoned(it, "key-reclaimed") }
        return claim
    }

    /** Moves a run along [RunStatus.next]; a terminal status stamps `ended_at`. [error] lands in `runs.error`. */
    fun markStatus(
        runId: UUID,
        to: RunStatus,
        error: JsonElement? = null,
    ) {
        transaction {
            val from =
                Runs
                    .select(Runs.status)
                    .where { Runs.id eq runId }
                    .forUpdate()
                    .firstOrNull()
                    ?.let { RunStatus.of(it[Runs.status]) }
                    ?: throw NoSuchRun(runId)
            if (to !in from.next) throw IllegalRunTransition(runId, from, to)
            Runs.update({ Runs.id eq runId }) {
                it[status] = to.wire
                if (to.terminal) it[endedAt] = clock.instant().utc()
                if (error != null) it[Runs.error] = error
            }
        }
    }

    /** Idempotent begin: a retry cannot regress a completed decision or resurrect a terminal/waiting run. */
    fun startEvaluation(runId: UUID) {
        outermost("startEvaluation")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val from = RunStatus.of(Runs.select(Runs.status).where { Runs.id eq runId }.single()[Runs.status])
            if (from !in setOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED)) {
                throw IllegalRunTransition(runId, from, RunStatus.RUNNING)
            }
            if (isSealed(runId)) throw ProtocolSealed(runId)
            ensureStagingAvailable(runId)
            if (from != RunStatus.EVALUATED) ensureRunBudget(runId, defaultBudget, clock)
            if (from == RunStatus.OPEN) Runs.update({ Runs.id eq runId }) { it[status] = RunStatus.RUNNING.wire }
        }
    }

    /**
     * Executor failure, conditional on an executing status. Repeated/concurrent reports are harmless and cannot
     * replace CLOSED/ABANDONED/WAITING (e.g. another claimant already abandoned this run). The caller may retry
     * a failed journal attempt. No exception text or bearer is stored by default.
     */
    fun failActiveRun(
        runId: UUID,
        error: JsonElement? = null,
        protocol: Boolean = false,
    ): Boolean {
        outermost("failActiveRun")
        return recordFailure(runId, error ?: JsonObject(mapOf("code" to JsonPrimitive("internal"))), protocol)
    }

    private fun recordFailure(
        runId: UUID,
        error: JsonElement,
        protocol: Boolean,
        refusedIsland: String? = null,
    ): Boolean {
        // The conditional UPDATE locks the run and selects the first terminal outcome. Suppression and the
        // location update share its transaction, so an observer sees either all of that failure or none of it.
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val now = clock.instant().utc()
            val failed =
                Runs
                    .updateReturning(
                        terminalColumns,
                        {
                            (Runs.id eq runId) and
                                (
                                    Runs.status inList
                                        listOf(RunStatus.OPEN.wire, RunStatus.RUNNING.wire, RunStatus.EVALUATED.wire)
                                )
                        },
                    ) {
                        it[status] = RunStatus.FAILED.wire
                        it[endedAt] = now
                        it[Runs.error] = error
                    }.singleOrNull() ?: return@transaction RunTransition(false)
            if (refusedIsland != null && !onRouteSilent(runId)) {
                Runs.update({ Runs.id eq runId }) { it[Runs.refusedIsland] = refusedIsland }
            }
            if (protocol && !isSealed(runId)) {
                val entry =
                    JsonObject(
                        mapOf(
                            "event" to JsonPrimitive("failed"),
                            "status" to JsonPrimitive(RunStatus.FAILED.wire),
                            "error" to error,
                        ),
                    )
                insertProtocol(runId, ProtocolSection.AUTOMATION, entry, now)
            }
            RunTransition(true, failed.toTerminalRun())
        }.observeAfterCommit()
    }

    /**
     * Session failure callback: preserve the public code without storing exception text or credentials. S2.8 (D-239):
     * a preview refusal's detail (wiring, action, kind, expression, cause — never SQL or a bound value) is stored too
     * and written into the run's protocol as an `automation` `failed` entry, so the failed evaluation names its cause.
     */
    fun failExecution(
        runId: UUID,
        cause: Exception,
    ) {
        outermost("failExecution")
        val refusal = cause as? AutomationException
        val code = refusal?.code?.code ?: "internal"
        val detail =
            refusal
                ?.takeIf { it.code == ErrorCode.PREVIEW_UNSUPPORTED }
                ?.detail as? JsonObject
        val error =
            JsonObject(
                buildMap {
                    put("code", JsonPrimitive(code))
                    detail?.let { put("detail", it) }
                },
            )
        val island = (refusal as? LocatedGuardRefusal)?.takeIf { it.runId == runId }?.island
        recordFailure(runId, error, protocol = detail != null, refusedIsland = island)
    }

    /** Remove only expired refusal locations. The run and public error code remain available. */
    fun purgeExpiredRefusalLocations() {
        outermost("purgeExpiredRefusalLocations")
        transaction {
            exec(
                """
                WITH expired AS (
                    SELECT id FROM automation.runs
                    WHERE refused_island IS NOT NULL AND ended_at <= ?::timestamptz
                    ORDER BY ended_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
                )
                UPDATE automation.runs SET refused_island = NULL FROM expired WHERE runs.id = expired.id
                """.trimIndent(),
                listOf(TextColumnType() to clock.instant().minus(protocolHistory).toString()),
            )
        }
    }

    /** Reads enforce the same cutoff before this bounded maintenance pass gets to a run. */
    fun purgeExpiredRouteHistory() {
        outermost("purgeExpiredRouteHistory")
        val cutoff = clock.instant().minus(protocolHistory).truncatedTo(ChronoUnit.MICROS)
        transaction {
            exec(
                """
                WITH expired AS (
                    SELECT id FROM automation.runs
                    WHERE route_history = 'available' AND ended_at <= ?::timestamptz
                    ORDER BY ended_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
                ), marked AS (
                    UPDATE automation.runs SET route_history = 'expired'
                    FROM expired WHERE runs.id = expired.id RETURNING runs.id
                )
                DELETE FROM automation.run_route_rows WHERE run IN (SELECT id FROM marked)
                """.trimIndent(),
                listOf(TextColumnType() to cutoff.toString()),
            )
        }
    }

    /**
     * Commit evaluation as one transaction: immutable decision evidence and EVALUATED status. The decision
     * section is the run's durable verdict summary; no second mutable copy can drift from the protocol.
     * Retries accept the identical payload only. A late worker cannot resurrect an abandoned/failed/closed run.
     */
    fun completeEvaluation(
        runId: UUID,
        result: EvaluationResult,
    ) = completeEvaluationStep(runId, result, preview = null, routes = null)

    /** P1 runtime completion: preview, action/write evidence, decision and status commit together. */
    fun completeEvaluation(
        runId: UUID,
        result: EvaluationResult,
        preview: PreviewPlan,
    ) = completeEvaluationStep(runId, result, preview, routes = null)

    fun completeEvaluation(
        runId: UUID,
        result: EvaluationResult,
        preview: PreviewPlan,
        routes: Map<String, List<JsonObject>>,
    ) = completeEvaluationStep(runId, result, preview, routes)

    private fun completeEvaluationStep(
        runId: UUID,
        result: EvaluationResult,
        preview: PreviewPlan?,
        routes: Map<String, List<JsonObject>>?,
    ) {
        outermost("completeEvaluation")
        require(preview == null || preview.run == runId.toString()) { "preview belongs to another run" }
        preview?.let { require(UUID.fromString(it.batch).toString() == it.batch) { "invalid preview batch id" } }
        require(
            routes == null ||
                routes.mapValues { it.value.size.toLong() } == result.verdict.routes.mapValues { it.value.rowCount },
        ) {
            "route evidence must include every row of every published route"
        }
        val payload = Json.encodeToJsonElement(result)
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val runRow = Runs.select(Runs.status, Runs.routeHistory).where { Runs.id eq runId }.single()
            val from = RunStatus.of(runRow[Runs.status])
            if (from !in setOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED)) {
                throw IllegalRunTransition(runId, from, RunStatus.EVALUATED)
            }
            if (isSealed(runId)) throw ProtocolSealed(runId)
            ensureStagingAvailable(runId)
            val existing =
                RunProtocol
                    .selectAll()
                    .where {
                        (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.DECISION.wire)
                    }.toList()
            if (existing.isNotEmpty()) {
                check(
                    existing.size == 1 &&
                        sameJson(existing.single()[RunProtocol.payload], payload) &&
                        from == RunStatus.EVALUATED,
                ) {
                    "a pinned run's decision cannot change"
                }
                preview?.let { checkPreview(runId, it) }
                routes?.let {
                    check(runRow[Runs.routeHistory] == RouteHistoryAvailability.AVAILABLE.wire) {
                        "a pinned run's route evidence cannot change"
                    }
                    checkRouteHistory(runId, it)
                }
            } else {
                ensureRunBudget(runId, defaultBudget, clock)
                preview?.let {
                    insertPreview(runId, it)
                    ensureRunBudget(runId, defaultBudget, clock)
                }
                routes?.let {
                    insertRouteHistory(runId, it)
                    ensureRunBudget(runId, defaultBudget, clock)
                }
                RunProtocol.insert {
                    it[run] = runId
                    it[section] = ProtocolSection.DECISION.wire
                    it[seq] = 1
                    it[RunProtocol.payload] = payload
                    it[at] = clock.instant().utc()
                }
                Runs.update({ Runs.id eq runId }) {
                    it[status] = RunStatus.EVALUATED.wire
                    if (routes != null) it[routeHistory] = RouteHistoryAvailability.AVAILABLE.wire
                }
            }
        }
    }

    /** Held run lock, same transaction as the decision. No model tables or outbound task rows are touched. */
    private fun insertPreview(
        runId: UUID,
        preview: PreviewPlan,
    ) {
        val runRow = Runs.selectAll().where { Runs.id eq runId }.single()
        // S2.2: a wet run journals the same staged plan; its close applies it (contracts §4 `auto`).
        check(runRow[Runs.batchId] == null) { "a preview requires an unbatched run" }
        check(Batches.selectAll().where { Batches.run eq runId }.empty()) { "a run already has a batch" }
        val id = UUID.fromString(preview.batch)
        Batches.insert {
            it[Batches.id] = id
            it[Batches.run] = runId
            it[state] = "preview"
            it[rows] = preview.rows.size
        }
        BatchRows.batchInsert(preview.rows, shouldReturnGeneratedValues = false) { item ->
            this[BatchRows.batch] = id
            this[BatchRows.seq] = item.seq
            this[BatchRows.entity] = item.entity
            this[BatchRows.op] = item.op
            this[BatchRows.key] = item.key
            this[BatchRows.row] = ApplyRow.journaled(item)
            this[BatchRows.groupKey] = item.group
            this[BatchRows.status] = "staged"
        }
        val at = clock.instant().utc()
        val first = nextSeq(runId, ProtocolSection.ACTIONS)
        RunProtocol.batchInsert(
            preview.actions.withIndex().toList(),
            shouldReturnGeneratedValues = false,
        ) { (index, action) ->
            this[RunProtocol.run] = runId
            this[RunProtocol.section] = ProtocolSection.ACTIONS.wire
            this[RunProtocol.seq] = first + index
            this[RunProtocol.payload] = action.payload()
            this[RunProtocol.at] = at
        }
        RunProtocol.insert {
            it[run] = runId
            it[section] = ProtocolSection.WRITES.wire
            it[seq] = nextSeq(runId, ProtocolSection.WRITES)
            it[payload] = Json.encodeToJsonElement(preview.evidence())
            it[RunProtocol.at] = at
        }
        Runs.update({ Runs.id eq runId }) { it[batchId] = id }
    }

    private fun checkPreview(
        runId: UUID,
        preview: PreviewPlan,
    ) {
        val id = Runs.select(Runs.batchId).where { Runs.id eq runId }.single()[Runs.batchId]
        check(id?.toString() == preview.batch) { "a pinned run's preview cannot change" }
        val stored = batchPlan(runId, requireNotNull(id))
        check(
            stored.rows.size == preview.rows.size &&
                stored.rows.zip(preview.rows).all { (a, b) ->
                    a.seq == b.seq &&
                        a.entity == b.entity &&
                        a.op == b.op &&
                        sameJson(a.key, b.key) &&
                        sameJson(a.group, b.group) &&
                        sameJson(a.storedRow(), b.storedRow())
                },
        ) {
            "a pinned run's preview rows cannot change"
        }
        val actions = previewActions(runId)
        check(
            actions.size == preview.actions.size &&
                actions.zip(preview.actions).all { (a, b) -> sameJson(a.payload(), b.payload()) },
        ) {
            "a pinned run's action preview cannot change"
        }
        val writes =
            RunProtocol
                .select(RunProtocol.payload)
                .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.WRITES.wire) }
                .toList()
        check(
            writes.size == 1 &&
                sameJson(writes.single()[RunProtocol.payload], Json.encodeToJsonElement(preview.evidence())),
        ) {
            "a pinned run's write preview cannot change"
        }
    }

    private fun previewActions(runId: UUID): List<DryRunAction> =
        RunProtocol
            .selectAll()
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.ACTIONS.wire) }
            .orderBy(RunProtocol.seq to SortOrder.ASC)
            .mapNotNull { entry ->
                val payload = entry[RunProtocol.payload]
                if ((payload as? JsonObject)?.get("event") ==
                    JsonPrimitive("preview")
                ) {
                    Json.decodeFromJsonElement<DryRunAction>(payload)
                } else {
                    null
                }
            }

    private fun batchPlan(
        runId: UUID,
        id: UUID,
    ): RunBatchPlan {
        val batch = Batches.selectAll().where { (Batches.id eq id) and (Batches.run eq runId) }.single()
        val mode =
            when (batch[Batches.state]) {
                "preview" -> "preview"
                "committed", "reverted" -> "auto"
                "held" -> "hold"
                else -> error("unknown batch state ${batch[Batches.state]}")
            }
        val stored =
            BatchRows
                .selectAll()
                .where { BatchRows.batch eq id }
                .orderBy(
                    BatchRows.seq to SortOrder.ASC,
                ).toList()
        val rows =
            stored.map {
                ApplyRow.restore(
                    it[BatchRows.seq],
                    it[BatchRows.entity],
                    it[BatchRows.op],
                    it[BatchRows.key],
                    it[BatchRows.row],
                    it[BatchRows.groupKey],
                )
            }
        check(rows.size == batch[Batches.rows]) { "batch row count differs from its header" }
        check(rows.map { it.seq } == (1..rows.size).toList()) { "batch sequence is not contiguous" }
        val statuses =
            stored.map {
                BatchRowStatus(
                    it[BatchRows.seq],
                    it[BatchRows.status],
                    it[BatchRows.error],
                    (it[BatchRows.row] as? JsonObject)?.get("prior") as? JsonObject,
                    ((it[BatchRows.row] as? JsonObject)?.get(HISTORY_OUTCOME) as? JsonPrimitive)?.content,
                    ((it[BatchRows.row] as? JsonObject)?.get(HISTORY_AT) as? JsonPrimitive)?.content,
                    (it[BatchRows.row] as? JsonObject)?.get(DECIDED) as? JsonObject,
                    (
                        (it[BatchRows.row] as? JsonObject)?.get(
                            org.tatrman.automation.apply.ApplyRow.REQUEST,
                        ) as? JsonPrimitive
                    )?.content,
                )
            }
        return RunBatchPlan(id.toString(), runId.toString(), rows, mode, statuses)
    }

    /**
     * S2.2: what the close of an `auto` run applies — the journaled plan, its action evidence (an action's `set:` and
     * `transition` are one compare-and-set) and every outcome an earlier close attempt recorded. The run must still be
     * within its budget before any row leaves; a closed run answers its committed state for an idempotent retry.
     * [ApplyState.deadline] is the original absolute deadline: every request of the apply is bounded by what remains.
     */
    fun applyState(
        runId: UUID,
        subject: String,
    ): ApplyState {
        require(subject.isNotBlank())
        outermost("applyState")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .selectAll()
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            val status = RunStatus.of(row[Runs.status])
            if (status !in setOf(RunStatus.EVALUATED, RunStatus.CLOSED, RunStatus.WAITING)) {
                throw IllegalRunTransition(runId, status, RunStatus.CLOSED)
            }
            val batchId = row[Runs.batchId] ?: throw NoRunBatch(runId)
            if (status == RunStatus.EVALUATED && !row[Runs.dryRun]) {
                if (isSealed(runId)) throw ProtocolSealed(runId)
                ensureRunBudget(runId, defaultBudget, clock, wetClose = true)
            }
            val plan = batchPlan(runId, batchId)
            // Only a run that still applies reads it (the close and perform apply an `evaluated` run only).
            val settlement = if (status == RunStatus.EVALUATED) settled(row) else Settlement()
            ApplyState(
                batchId,
                row[Runs.runAs].orEmpty(),
                status,
                row[Runs.dryRun],
                plan,
                previewActions(runId),
                plan.statuses
                    .filter { it.status != "staged" || it.error != null }
                    .associate {
                        it.seq to
                            RowOutcome(
                                it.seq,
                                it.status,
                                it.error,
                                it.prior,
                                it.history,
                                it.historyAt?.let(Instant::parse),
                                it.request,
                            )
                    },
                runDeadline(runId, defaultBudget),
                settlement.settled,
                settlement.unknown,
            )
        }
    }

    /** The durable in-flight marker, set before a request leaves: a retried close reads it as an unknown outcome. */
    fun beginApply(
        batch: UUID,
        seqs: List<Int>,
        /** review-258 B3: the door request's id, kept with each row ([ApplyRow.REQUEST]); null = not recorded. */
        request: String? = null,
    ) {
        outermost("beginApply")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val staged = (BatchRows.batch eq batch) and (BatchRows.seq inList seqs) and (BatchRows.status eq "staged")
            if (request == null) {
                BatchRows.update({ staged }) { it[error] = RowOutcome.IN_FLIGHT }
                return@transaction
            }
            for (r in BatchRows.selectAll().where { staged }.toList()) {
                BatchRows.update({ (BatchRows.batch eq batch) and (BatchRows.seq eq r[BatchRows.seq]) }) {
                    it[error] = RowOutcome.IN_FLIGHT
                    it[row] =
                        JsonObject(
                            (r[BatchRows.row] as? JsonObject).orEmpty() +
                                (org.tatrman.automation.apply.ApplyRow.REQUEST to JsonPrimitive(request)),
                        )
                }
            }
        }
    }

    /** Undo only the in-flight marks of a request that never left because its journal write used up the budget. */
    fun releaseApply(
        batch: UUID,
        seqs: List<Int>,
    ) {
        outermost("releaseApply")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            BatchRows.update({
                (BatchRows.batch eq batch) and (BatchRows.seq inList seqs) and (BatchRows.status eq "staged") and
                    (BatchRows.error eq RowOutcome.IN_FLIGHT)
            }) { it[error] = null }
        }
    }

    /**
     * Per-row outcomes as the door answered them; an `update`/`transition` keeps its `prior`, and a transition its
     * history sub-outcome (as `history_outcome`: the payload's own `history` is the §4 flag), in `batch_rows.row`.
     */
    fun recordApply(
        batch: UUID,
        outcomes: List<RowOutcome>,
    ) {
        outermost("recordApply")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            for (outcome in outcomes) {
                val stored =
                    BatchRows
                        .select(BatchRows.row)
                        .where { (BatchRows.batch eq batch) and (BatchRows.seq eq outcome.seq) }
                        .single()[BatchRows.row]
                BatchRows.update({ (BatchRows.batch eq batch) and (BatchRows.seq eq outcome.seq) }) {
                    it[status] = outcome.status
                    it[error] = outcome.error
                    if (stored is JsonObject &&
                        (outcome.prior != null || outcome.history != null || outcome.settledBy != null)
                    ) {
                        val evidence =
                            listOfNotNull(
                                outcome.prior?.let { p -> "prior" to p },
                                outcome.history?.let { h -> HISTORY_OUTCOME to JsonPrimitive(h) },
                                outcome.committedAt?.let { a -> HISTORY_AT to JsonPrimitive(a.toString()) },
                                // review-303 F3: what a `skipped · settled` row matched, carried to the next window.
                                outcome.settledBy?.let { b -> ApplyRow.SETTLED_BY to b },
                            )
                        it[row] = JsonObject(stored + evidence)
                    }
                }
            }
        }
    }

    fun readRunBatch(
        runId: UUID,
        subject: String,
    ): RunBatchPlan {
        require(subject.isNotBlank())
        outermost("readRunBatch")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .select(Runs.batchId)
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            batchPlan(runId, row[Runs.batchId] ?: throw NoRunBatch(runId))
        }
    }

    /**
     * Appends one entry to a section of the run's protocol (D-110: INSERT-only) and answers its `seq`. The run
     * row is locked first, so two appends to one run serialize and number their entries without a gap or a
     * clash. A sealed protocol refuses every append.
     *
     * READ COMMITTED, not the pool's REPEATABLE READ: under REPEATABLE READ the snapshot is taken by the first
     * statement — the lock itself — so an append that waited for the lock would still read the seq the earlier
     * append had replaced, and clash with it. Under READ COMMITTED each statement after the lock sees the
     * earlier append. The isolation is only set on a transaction of its own, so the append never runs inside
     * another.
     */
    fun appendProtocol(
        runId: UUID,
        section: ProtocolSection,
        payload: JsonElement,
    ): Int {
        outermost("appendProtocol")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            if (isSealed(runId)) throw ProtocolSealed(runId)
            insertProtocol(runId, section, payload, clock.instant().utc())
        }
    }

    /** One protocol entry at the section's next seq; the caller holds the run row (READ COMMITTED). */
    private fun insertProtocol(
        runId: UUID,
        section: ProtocolSection,
        payload: JsonElement,
        at: java.time.OffsetDateTime,
    ): Int {
        val seq = nextSeq(runId, section)
        RunProtocol.insert {
            it[run] = runId
            it[RunProtocol.section] = section.wire
            it[RunProtocol.seq] = seq
            it[RunProtocol.payload] = payload
            it[RunProtocol.at] = at
        }
        return seq
    }

    /** Seals the protocol at close: a `{"sealed": true}` entry in `automation`, after which nothing appends. */
    fun sealProtocol(runId: UUID): Int = appendProtocol(runId, ProtocolSection.AUTOMATION, SEALED)

    /**
     * P1 close consumes a completed dry-run preview. Owner lookup, final write evidence, closure/seal and
     * ended_at are one locked transaction. No executor/current bundle is needed, even for a restarted retry.
     * A pending evaluation must finish first; close never starts work or converts a wet/held batch to preview.
     */
    fun closePreview(
        runId: UUID,
        subject: String,
    ): CloseResult {
        require(subject.isNotBlank())
        outermost("closePreview")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val row =
                Runs
                    .selectAll()
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .forUpdate()
                    .firstOrNull() ?: throw NoSuchRun(runId)
            // S3.5 (contract 4): an answer run decided at Open; it has nothing to close.
            if (row[Runs.kind] == RUN_KIND_ANSWER) throw answerRun(runId)
            val from = RunStatus.of(row[Runs.status])
            // S2.3: a waiting run is a wet run whose close already committed its `auto` rows and held the rest.
            if (from == RunStatus.WAITING) throw WetRunClose(runId)
            if (from !in setOf(RunStatus.EVALUATED, RunStatus.CLOSED)) {
                throw IllegalRunTransition(runId, from, RunStatus.CLOSED)
            }
            if (!row[Runs.dryRun]) throw WetRunClose(runId)
            val batchId = row[Runs.batchId] ?: throw NoRunBatch(runId)
            val batch = Batches.selectAll().where { (Batches.id eq batchId) and (Batches.run eq runId) }.single()
            check(batch[Batches.state] == "preview") { "P1 close requires a preview batch" }
            val result =
                CloseResult(
                    status = RunStatus.CLOSED.wire,
                    batch = RunBatch(batchId.toString(), batch[Batches.state], batch[Batches.rows]),
                    protocolRef = row[Runs.protocolRef] ?: "/automation/runs/$runId/protocol",
                )
            if (from == RunStatus.CLOSED) {
                check(isSealed(runId) && row[Runs.endedAt] != null) { "closed run is missing its seal/end time" }
                return@transaction RunTransition(result)
            }
            if (isSealed(runId)) throw ProtocolSealed(runId)
            ensureStagingAvailable(runId)
            ensureRunBudget(runId, defaultBudget, clock)
            val now = clock.instant().utc()
            // The preview summary at evaluate is retained; this final entry records that close applied zero rows.
            val writes =
                kotlinx.serialization.json.buildJsonObject {
                    put("event", JsonPrimitive("closed"))
                    put("batch", JsonPrimitive(batchId.toString()))
                    put("state", JsonPrimitive("preview"))
                    put("rows", JsonPrimitive(batch[Batches.rows]))
                    put("applied", JsonPrimitive(0))
                }
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.WRITES.wire
                it[seq] = nextSeq(runId, ProtocolSection.WRITES)
                it[payload] = writes
                it[at] = now
            }
            seal(runId, batchId, dryRun = true, now, row[Runs.program], row[Runs.port], advance = false)
            ensureRunBudget(runId, defaultBudget, clock)
            val closed =
                Runs
                    .updateReturning(terminalColumns, { Runs.id eq runId }) {
                        it[status] = RunStatus.CLOSED.wire
                        it[endedAt] = now
                    }.single()
            RunTransition(result, closed.toTerminalRun())
        }.observeAfterCommit()
    }

    /**
     * S2.2 close of an `auto` run, after its rows were applied: the batch becomes `committed` (by the run's `run_as`),
     * the final `writes` entry counts each entity's applied/failed/skipped/unknown rows and the `stale-state` ones;
     * both `writes.history` and `writes.entities[entity].history` count final `{applied, failed, unknown}` history
     * sub-outcomes separately from the row counts (D-180, contracts §5). Failed/unknown history remains final on retry.
     * The protocol is sealed with CLOSED in one locked transaction. A row still pristine `staged`, or a transition still
     * `history: pending`, refuses: the apply did not finish. Like the preview close, it is fenced by the run's original
     * deadline before and after the evidence is written (`close-deadline-exceeded`; the batch stays `preview`). A committed batch with failures is still `committed` (the verdict stands, D-67).
     */
    fun closeCommitted(
        runId: UUID,
        subject: String,
    ): CloseResult {
        require(subject.isNotBlank())
        outermost("closeCommitted")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val row =
                Runs
                    .selectAll()
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .forUpdate()
                    .firstOrNull() ?: throw NoSuchRun(runId)
            val from = RunStatus.of(row[Runs.status])
            if (from !in setOf(RunStatus.EVALUATED, RunStatus.CLOSED, RunStatus.WAITING)) {
                throw IllegalRunTransition(runId, from, RunStatus.CLOSED)
            }
            check(!row[Runs.dryRun]) { "a committed close requires a wet run" }
            val batchId = row[Runs.batchId] ?: throw NoRunBatch(runId)
            val batch = Batches.selectAll().where { (Batches.id eq batchId) and (Batches.run eq runId) }.single()
            val protocolRef = row[Runs.protocolRef] ?: "/automation/runs/$runId/protocol"
            if (from == RunStatus.CLOSED) {
                check(isSealed(runId) && row[Runs.endedAt] != null) { "closed run is missing its seal/end time" }
                check(batch[Batches.state] in setOf("committed", "reverted")) {
                    "a closed wet run has an uncommitted batch"
                }
                return@transaction RunTransition(
                    CloseResult(
                        RunStatus.CLOSED.wire,
                        RunBatch(batchId.toString(), batch[Batches.state], batch[Batches.rows]),
                        protocolRef,
                    ),
                )
            }
            if (from == RunStatus.WAITING) {
                // S2.3: the close already committed the auto rows and sealed; the held groups await their decisions.
                check(isSealed(runId) && batch[Batches.state] == "held") { "a waiting run has no held batch" }
                return@transaction RunTransition(
                    CloseResult(
                        RunStatus.WAITING.wire,
                        RunBatch(batchId.toString(), "held", batch[Batches.rows]),
                        protocolRef,
                    ),
                )
            }
            if (isSealed(runId)) throw ProtocolSealed(runId)
            check(batch[Batches.state] == "preview") { "the run's batch was already committed" }
            ensureRunBudget(runId, defaultBudget, clock, wetClose = true)
            val all = BatchRows.selectAll().where { BatchRows.batch eq batchId }.toList()
            // S2.3: the rows of an `approval: required` action wait in their groups; the close applied only the rest.
            val held = all.filter(::undecidedHeld)
            val rows = all - held.toSet()
            check(rows.none { it[BatchRows.status] == "staged" && it[BatchRows.error] == null }) {
                "the apply did not finish: a row was never sent"
            }
            check(
                rows.none {
                    (it[BatchRows.row] as? JsonObject)?.get(HISTORY_OUTCOME) ==
                        JsonPrimitive(RowOutcome.HISTORY_PENDING)
                },
            ) { "the apply did not finish: a transition's history request is unanswered" }
            val now = clock.instant().utc()
            val waiting = held.isNotEmpty()
            val outcome = if (waiting) "held" else "committed"
            Batches.update({ Batches.id eq batchId }) {
                it[state] = outcome
                if (!waiting) {
                    it[committedBy] = row[Runs.runAs]
                    it[committedAt] = now
                }
            }
            val writes = finalWrites("closed", outcome, batchId, all, held)
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.WRITES.wire
                it[seq] = nextSeq(runId, ProtocolSection.WRITES)
                it[payload] = writes
                it[at] = now
            }
            // D-195 (C) + D-202 (F5): a transient row ([RowOutcome.holds]: unknown, a door/transport failure) holds the
            // watermark — the run seals and the next window starts from the old last_to. A settled failure (stale-state,
            // D-201; a policy or validation refusal), a held row (a decision is pending, F4) and history sub-outcomes do not.
            val holdsWatermark = rows.any { RowOutcome.holds(it[BatchRows.status], it[BatchRows.error]) }
            seal(runId, batchId, dryRun = false, now, row[Runs.program], row[Runs.port], advance = !holdsWatermark)
            ensureRunBudget(runId, defaultBudget, clock, wetClose = true)
            val status = if (waiting) RunStatus.WAITING else RunStatus.CLOSED
            val updated =
                Runs
                    .updateReturning(terminalColumns, { Runs.id eq runId }) {
                        it[Runs.status] = status.wire
                        // D-97: the last group's decision ends a waiting run.
                        if (!waiting) it[endedAt] = now
                    }.single()
            RunTransition(
                CloseResult(status.wire, RunBatch(batchId.toString(), outcome, all.size), protocolRef),
                if (waiting) null else updated.toTerminalRun(),
            )
        }.observeAfterCommit()
    }

    /** A row no request ever carried: still `staged`, without an in-flight or unknown mark. */
    private fun neverSent(r: ResultRow): Boolean = r[BatchRows.status] == "staged" && r[BatchRows.error] == null

    /**
     * The final `writes` entry of a wet run's batch: every row but the [held] ones by outcome, overall and per entity,
     * with the `state_history` sub-outcomes apart. Held rows are counted on their own, with their groups.
     * An abandoned run can also hold rows that never left; with [countUnsent] they are `unsent`, so the counts still add
     * up to `rows`. Its unanswered history requests (`pending`) count as `unknown`. A committed close has neither.
     */
    private fun finalWrites(
        event: String,
        state: String,
        batchId: UUID,
        all: List<ResultRow>,
        held: List<ResultRow>,
        countUnsent: Boolean = false,
    ): JsonObject {
        val rows = all - held.toSet()
        val buckets = listOf("applied", "failed", "skipped", "unknown") + listOf("unsent").filter { countUnsent }

        fun bucket(r: ResultRow): String =
            when {
                countUnsent && neverSent(r) -> "unsent"
                r[BatchRows.status] == "staged" -> "unknown"
                else -> r[BatchRows.status]
            }

        fun rowCounts(list: List<ResultRow>): Map<String, JsonPrimitive> {
            val counts = list.groupingBy(::bucket).eachCount()
            return buckets.associateWith { JsonPrimitive(counts[it] ?: 0) }
        }

        fun historyCounts(list: List<ResultRow>): JsonObject {
            val counts =
                list
                    .mapNotNull {
                        ((it[BatchRows.row] as? JsonObject)?.get(HISTORY_OUTCOME) as? JsonPrimitive)?.content
                    }.groupingBy { if (it == RowOutcome.HISTORY_PENDING) "unknown" else it }
                    .eachCount()
            return JsonObject(listOf("applied", "failed", "unknown").associateWith { JsonPrimitive(counts[it] ?: 0) })
        }
        return kotlinx.serialization.json.buildJsonObject {
            put("event", JsonPrimitive(event))
            put("batch", JsonPrimitive(batchId.toString()))
            put("state", JsonPrimitive(state))
            put("rows", JsonPrimitive(all.size))
            rowCounts(rows).forEach { (name, count) -> put(name, count) }
            put("staleState", JsonPrimitive(rows.count { it[BatchRows.error] == RowOutcome.STALE_STATE }))
            // Rows a re-read did not resend (counted in `skipped` too).
            put(
                "settled",
                JsonPrimitive(
                    rows.count { it[BatchRows.status] == "skipped" && it[BatchRows.error] == RowOutcome.SETTLED },
                ),
            )
            // Unknown outcomes a read proved applied (counted in `applied` too).
            put("reconciled", JsonPrimitive(rows.count { it[BatchRows.error] == RowOutcome.RECONCILED }))
            put("history", historyCounts(rows))
            if (held.isNotEmpty()) {
                // Held rows are counted apart, with their groups; each decision appends after the seal.
                put("held", JsonPrimitive(held.size))
                put("groups", JsonPrimitive(held.map { it[BatchRows.groupKey] }.distinct().size))
            }
            put(
                "entities",
                JsonObject(
                    rows.groupBy { it[BatchRows.entity] }.toSortedMap().mapValues { (_, list) ->
                        JsonObject(rowCounts(list) + ("history" to historyCounts(list)))
                    },
                ),
            )
        }
    }

    /** The closure entry and the seal after it, in `automation`; answers the seal's `seq`. */
    private fun insertClosure(
        runId: UUID,
        batchId: UUID,
        event: String,
        dryRun: Boolean,
        now: OffsetDateTime,
    ): Int {
        val closure =
            kotlinx.serialization.json.buildJsonObject {
                put("event", JsonPrimitive(event))
                put("status", JsonPrimitive(event))
                put("dryRun", JsonPrimitive(dryRun))
                put("batch", JsonPrimitive(batchId.toString()))
            }
        insertProtocol(runId, ProtocolSection.AUTOMATION, closure, now)
        return insertProtocol(runId, ProtocolSection.AUTOMATION, SEALED, now)
    }

    /**
     * The closure entry and the seal (and, for a wet run over a resolved window, the watermark's advance). Then D-80: a program with `protocol: on_route` whose run fired no non-`none`
     * route keeps no protocol document — every entry but the seal is removed (the D-73 retention opt-in, in this
     * transaction). The `runs` row and the batch stay: the ledger still knows the run, the 400-day record is omitted.
     */
    private fun seal(
        runId: UUID,
        batchId: UUID,
        dryRun: Boolean,
        now: OffsetDateTime,
        program: String?,
        port: JsonElement,
        advance: Boolean,
    ) {
        require(!(dryRun && advance)) { "a dry run never advances the watermark" }
        val sealSeq = insertClosure(runId, batchId, "closed", dryRun, now)
        if (advance) {
            // D-143 (S3.2 T2): a wet windowed run's seal advances the program's watermark, in this transaction
            // (review-280 F7: [program] and [port] come from the row the close already holds FOR UPDATE);
            // D-195 (C) + D-202 (F5): not when the close had a transient row ([RowOutcome.holds]; [advance] false).
            Watermark.advanceAtSeal(runId, program, port, now)
        }
        if (onRouteSilent(runId)) {
            val purged =
                Runs.update({ (Runs.id eq runId) and (Runs.routeHistory eq RouteHistoryAvailability.AVAILABLE.wire) }) {
                    it[routeHistory] = RouteHistoryAvailability.SUPPRESSED.wire
                }
            if (purged != 0) RunRouteRows.deleteWhere { RunRouteRows.run eq runId }
            val exec = TransactionManager.current()
            exec.exec("SET LOCAL automation.retention = 'on'")
            exec.exec(
                "DELETE FROM automation.run_protocol WHERE run = '$runId'::uuid " +
                    "AND NOT (section = 'automation' AND seq = $sealSeq)",
            )
            exec.exec("SET LOCAL automation.retention = 'off'")
        }
    }

    private fun onRouteSilent(runId: UUID): Boolean {
        fun entry(
            section: ProtocolSection,
            seq: Int,
        ) = RunProtocol
            .select(RunProtocol.payload)
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq section.wire) and (RunProtocol.seq eq seq) }
            .firstOrNull()
            ?.get(RunProtocol.payload) as? JsonObject
        val policy = (entry(ProtocolSection.AUTOMATION, 1)?.get("protocol") as? JsonPrimitive)?.content
        if (policy != "on_route" && policy != "on-route") return false
        val routes =
            ((entry(ProtocolSection.DECISION, 1)?.get("verdict") as? JsonObject)?.get("routes") as? JsonObject)
                ?: return false
        return routes.none { (name, summary) ->
            name != "none" &&
                (((summary as? JsonObject)?.get("rowCount") as? JsonPrimitive)?.content?.toLongOrNull() ?: 1L) > 0
        }
    }

    /**
     * S2.3: a held row whose group has no recorded decision — `group_key` set and no `decided` evidence, whatever its
     * apply progress (review-258 B4): a commit interrupted after journaling its rows `applied` (or in flight) is still
     * undecided, so another group's decision never closes the run without it (D-97).
     */
    private fun undecidedHeld(r: org.jetbrains.exposed.v1.core.ResultRow): Boolean =
        r[BatchRows.groupKey] != null &&
            (r[BatchRows.row] as? JsonObject)?.get(DECIDED) == null &&
            // D-206 (F9): a held row the close settled (an earlier run applied or rejected it) awaits no decision.
            !(r[BatchRows.status] == "skipped" && r[BatchRows.error] == RowOutcome.SETTLED)

    /**
     * S2.3: what a decision on one held group reads — the run (its pinned fps and names, for D-99), the batch, every
     * row of the group with its recorded outcome, and the action evidence. The run is not owner-filtered: the decider
     * is an operator (`role.ops`), not the run's caller. A group the batch does not hold is [NoHeldGroup].
     */
    fun heldGroup(
        runId: UUID,
        group: JsonObject,
    ): HeldGroup {
        outermost("heldGroup")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val run = Runs.selectAll().where { Runs.id eq runId }.firstOrNull() ?: throw NoSuchRun(runId)
            val batchId = run[Runs.batchId] ?: throw NoRunBatch(runId)
            val plan = batchPlan(runId, batchId)
            val seqs =
                plan.rows
                    .filter { it.group == group }
                    .map { it.seq }
                    .toSet()
            if (seqs.isEmpty()) throw NoHeldGroup(runId, group)
            val batch = Batches.selectAll().where { Batches.id eq batchId }.single()
            HeldGroup(
                runId,
                batchId,
                RunStatus.of(run[Runs.status]),
                batch[Batches.state],
                RunNames(
                    run[Runs.recipe],
                    run[Runs.program],
                    run[Runs.deployment],
                    run[Runs.bundle],
                    run[Runs.runAs],
                ),
                RunFingerprints(
                    run[Runs.fpText],
                    run[Runs.fpValues],
                    run[Runs.fpProgram],
                    run[Runs.fpDeployment],
                    run[Runs.modelFp],
                ),
                plan.rows.filter { it.seq in seqs },
                plan.statuses.filter { it.seq in seqs },
                previewActions(runId),
                run[Runs.budgetBatch]?.let(Duration::ofMillis) ?: run[Runs.budgetSync]?.let(Duration::ofMillis)
                    ?: defaultBudget,
                // review-293 F8 (✅R293-B): a held group's commit settles like the close.
                settled(run),
            )
        }
    }

    /**
     * D-202 (F2) + D-206 + review-303: what earlier wet runs of [run]'s program settled over a window that overlaps
     * [run]'s `[from, to)` — the re-read of a held range sends only the rest. Empty unless [run] is a wet watermark run.
     * Per program: another program's rows never settle this one's. Any run status (planner ~15:45, Found 4; review-293
     * F6): an applied row's effect is done whatever happened to its run afterwards. A row settles when its outcome is:
     * - `applied` (a reconciled one too);
     * - `failed` with a settled code ([RowOutcome.holds] false; D-206 F2: the re-read does not resend it beside the
     *   rows it rolled back);
     * - `skipped · rejected` (D-206 F9: an operator's decision is not asked again);
     * - `skipped · settled` (review-303 F3: the identity was in place — the settlement carries on to a run that overlaps
     *   only the settling one; its `settled_by` names the original outcome, which is carried on).
     * Never from a batch in state `reverted` or a revert batch (`rev_of` set; D-206 F7). An insert left `staged ·
     * unknown-outcome` or `in-flight` is returned apart ([Settlement.unknown], D-206 F10).
     *
     * **The latest write wins (review-303 F1, ✅R303-B).** Per (entity, key, op) only the latest write — by write time
     * (a held row's decision, else its run's start), not by window: a later re-run of an older window is the later write,
     * and a held row an operator commits after a debug replay applied is later than the replay (review-303 N1) — that
     * settled or lost a row of it counts. One write is one (run, write time): its digests (a current key has one insert
     * per route) are the settled identities, and an older lost insert is not reconciled against a newer write. A value that went A → B → A is therefore re-applied. A D-210 business-key insert
     * is unaffected: its values are constant.
     *
     * Identities are [RowIdentity.of] the journaled rows (the planner's [ApplyRow.settle] evidence where it set one); a
     * row without a key has none and never settles. Read in the caller's transaction.
     */
    private fun settled(run: org.jetbrains.exposed.v1.core.ResultRow): Settlement {
        val program = run[Runs.program] ?: return Settlement()
        if (run[Runs.dryRun]) return Settlement()
        val window = Watermark.keeping(run[Runs.port]) ?: return Settlement()
        val from = Instant.parse(window.getValue("from").jsonPrimitive.content).atOffset(ZoneOffset.UTC)
        val to = Instant.parse(window.getValue("to").jsonPrimitive.content).atOffset(ZoneOffset.UTC)

        class Latest(
            val run: String,
            val at: String,
        ) {
            val settled = linkedMapOf<RowIdentity, JsonObject>()
            val unknown = mutableListOf<Pair<RowIdentity, ApplyRow>>()
        }
        val latest = linkedMapOf<Triple<String, JsonObject, String>, Latest>()
        val tx = TransactionManager.current()
        tx.exec(
            // review-303 F5: only the rows that settle or were lost are read.
            """
            SELECT r.id::text, br.seq, br.entity, br.op, br.key::text, br.row::text, br.status, br.error,
              coalesce((br.row -> '${ApplyRow.DECIDED}' ->> 'at')::timestamptz, r.started_at)::text AS written
            FROM automation.runs r
            JOIN automation.batches b ON b.run = r.id
            JOIN automation.batch_rows br ON br.batch = b.id
            WHERE r.program = ? AND r.id <> ? AND NOT r.dry_run
              AND (r.port -> '${Watermark.PORT_KEY}' ->> 'from')::timestamptz < ?
              AND (r.port -> '${Watermark.PORT_KEY}' ->> 'to')::timestamptz > ?
              AND b.state <> 'reverted' AND b.rev_of IS NULL
              AND (br.status IN ('applied', 'failed')
                OR (br.status = 'skipped' AND br.error IN ('${RowOutcome.REJECTED}', '${RowOutcome.SETTLED}'))
                OR (br.status = 'staged' AND br.op = 'insert'
                  AND br.error IN ('${RowOutcome.UNKNOWN}', '${RowOutcome.IN_FLIGHT}')))
            ORDER BY written, r.started_at, r.id, br.seq
            """.trimIndent(),
            listOf<Pair<org.jetbrains.exposed.v1.core.IColumnType<*>, Any>>(
                org.jetbrains.exposed.v1.core
                    .TextColumnType() to program,
                org.jetbrains.exposed.v1.core.java
                    .UUIDColumnType() to run[Runs.id],
                org.jetbrains.exposed.v1.javatime
                    .JavaOffsetDateTimeColumnType() to to,
                org.jetbrains.exposed.v1.javatime
                    .JavaOffsetDateTimeColumnType() to from,
            ),
        ) { rs ->
            while (rs.next()) {
                val runId = rs.getString(1)
                // review-303 N1: a held row is written at its decision (commit or reject), any other at its run's start.
                val written = rs.getString(9)
                val status = rs.getString(7)
                val error = rs.getString(8)
                // The tables of settled and transient codes live in code (F5: the rest of the filter is SQL's).
                if (status == "failed" && RowOutcome.holds(status, error)) continue
                val data = rs.getString(6)?.let(Json::parseToJsonElement)
                val row =
                    ApplyRow.restore(
                        rs.getInt(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getString(5)?.let(Json::parseToJsonElement),
                        data,
                        null,
                    )
                val identity = RowIdentity.of(row) ?: continue
                val slot = Triple(identity.entity, identity.key, identity.op)
                val entry =
                    latest[slot]?.takeIf { it.run == runId && it.at == written }
                        ?: Latest(runId, written).also { latest[slot] = it }
                if (status == "staged") {
                    entry.unknown += identity to row
                } else {
                    entry.settled[identity] =
                        ((data as? JsonObject)?.get(ApplyRow.SETTLED_BY) as? JsonObject)
                            ?: kotlinx.serialization.json.buildJsonObject {
                                put("run", JsonPrimitive(runId))
                                put("status", JsonPrimitive(status))
                                put("error", error?.let(::JsonPrimitive) ?: JsonNull)
                            }
                }
            }
        }
        val settled = latest.values.flatMap { it.settled.entries }.associate { it.key to it.value }
        val unknown =
            latest.values
                .flatMap { it.unknown }
                .filter { it.first !in settled }
                .groupBy({ it.first }, { it.second })
        return Settlement(settled, unknown)
    }

    /**
     * S2.3 (Amendment 2026-11-03): records the decision on one held group, after its rows were applied (`commit`) or
     * instead of applying them (`reject`: the rows become `skipped`, error `rejected`). Every row of the group gets its
     * `decided` evidence; a `writes` entry is appended after the seal with `after_seal: true` (the seal stands, D-110).
     * When no undecided held row remains, the batch is `committed` by [by] and the run `closed` (D-97: the last decision
     * ends a waiting run). A group already decided answers its recorded decision and appends nothing.
     */
    fun decideHeld(
        runId: UUID,
        group: JsonObject,
        decision: String,
        by: String,
        /** S3.5: the answer run that decided the group; recorded in each row's `decided` and the `held-commit` entry. */
        answer: UUID? = null,
    ): HeldDecision {
        require(decision == "commit" || decision == "reject")
        require(by.isNotBlank())
        outermost("decideHeld")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val run = Runs.selectAll().where { Runs.id eq runId }.single()
            val batchId = run[Runs.batchId] ?: throw NoRunBatch(runId)
            val mine = groupRows(batchId, group)
            if (mine.isEmpty()) throw NoHeldGroup(runId, group)
            val recorded = (mine.first()[BatchRows.row] as? JsonObject)?.get(DECIDED) as? JsonObject
            if (recorded != null) {
                return@transaction RunTransition(
                    HeldDecision(
                        batchId.toString(),
                        group,
                        (recorded["decision"] as JsonPrimitive).content,
                        mine.count { it[BatchRows.status] == "applied" },
                        mine.count { it[BatchRows.status] == "skipped" },
                        RunStatus.of(run[Runs.status]).wire,
                        failed = mine.count { it[BatchRows.status] == "failed" },
                        unknown = mine.count { it[BatchRows.status] == "staged" },
                        replayed = true,
                        by = (recorded["by"] as? JsonPrimitive)?.content,
                    ),
                )
            }
            val attribution =
                kotlinx.serialization.json.buildJsonObject {
                    put("by", JsonPrimitive(by))
                    answer?.let { put("answer", JsonPrimitive(it.toString())) }
                }
            settleHeld(run, batchId, group, mine, decision, attribution)
        }.observeAfterCommit()
    }

    /**
     * D-267: after verification and under Held's decision lock, create the fallback run and decide the original group
     * in one transaction. The decision links a real run as soon as the expiry is recorded. That run's sealed outcome
     * alone says whether the hold applied. Retrying a verified occurrence resumes or replays the same run.
     */
    fun claimExpiredHold(
        original: UUID,
        group: JsonObject,
        evidence: JsonObject,
        active: Boolean,
        taskStartedAt: Instant,
        hold: RunOpen,
    ): Claim {
        outermost("claimExpiredHold")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(original)
            val run = Runs.selectAll().where { Runs.id eq original }.single()
            val batch = run[Runs.batchId] ?: throw NoRunBatch(original)
            val rows = groupRows(batch, group)
            if (rows.isEmpty()) throw NoHeldGroup(original, group)
            val decided = (rows.first()[BatchRows.row] as? JsonObject)?.get(DECIDED) as? JsonObject
            if (decided != null) {
                val holdId = (decided["holdRun"] as? JsonPrimitive)?.content
                if (decided["decision"] != JsonPrimitive("expire") || decided["expiry"] != evidence || holdId == null) {
                    expiryConflict("approval-already-decided", "the held group already has a different decision")
                }
                val id = UUID.fromString(holdId)
                val status = RunStatus.of(Runs.select(Runs.status).where { Runs.id eq id }.single()[Runs.status])
                return@transaction RunTransition(
                    when (status) {
                        RunStatus.CLOSED -> Claim.Replay(id, dryRun = false)
                        RunStatus.OPEN -> Claim.Running(id, status, dryRun = false)
                        else -> expiryConflict("hold-unavailable", "the verified expiry's hold cannot be resumed")
                    },
                )
            }
            if (!active || run[Runs.startedAt].toInstant() > taskStartedAt) {
                val message =
                    if (!active) {
                        "the process instance is no longer active"
                    } else {
                        "the approval task predates the original run"
                    }
                throw AutomationException(
                    ErrorCode.IDENTITY,
                    message,
                    JsonObject(mapOf("reason" to JsonPrimitive("unverified-expiry"))),
                )
            }
            val status = RunStatus.of(run[Runs.status])
            val batchState = Batches.select(Batches.state).where { Batches.id eq batch }.single()[Batches.state]
            if (status != RunStatus.WAITING || batchState != "held" || rows.none(::undecidedHeld)) {
                expiryConflict("approval-not-waiting", "the group is no longer waiting for a decision")
            }
            if (rows.any {
                    it[BatchRows.status] == "applied" ||
                        it[BatchRows.status] == "staged" &&
                        it[BatchRows.error] != null
                }
            ) {
                expiryConflict("commit-started", "a commit of this group has already sent rows")
            }
            val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
            val id = insertRun(hold, now)
            val attribution =
                kotlinx.serialization.json.buildJsonObject {
                    put("expiry", evidence)
                    put("holdRun", JsonPrimitive(id.toString()))
                }
            val settled = settleHeld(run, batch, group, rows, "expire", attribution)
            RunTransition(Claim.Claimed(id, startedAt = now), settled.terminal)
        }.observeAfterCommit()
    }

    private fun groupRows(
        batch: UUID,
        group: JsonObject,
    ): List<org.jetbrains.exposed.v1.core.ResultRow> =
        BatchRows
            .selectAll()
            .where { BatchRows.batch eq batch }
            .orderBy(BatchRows.seq to SortOrder.ASC)
            .filter { it[BatchRows.groupKey] == group }

    private fun expiryConflict(
        reason: String,
        message: String,
    ): Nothing =
        throw AutomationException(
            ErrorCode.CLOSE_NOT_READY,
            message,
            JsonObject(mapOf("reason" to JsonPrimitive(reason))),
        )

    /** The caller holds the original run lock. Preserve the seal and close only after the last group settles. */
    private fun settleHeld(
        run: ResultRow,
        batchId: UUID,
        group: JsonObject,
        mine: List<org.jetbrains.exposed.v1.core.ResultRow>,
        decision: String,
        attribution: JsonObject,
    ): RunTransition<HeldDecision> {
        val runId = run[Runs.id]
        val now = clock.instant().utc()
        val evidence =
            kotlinx.serialization.json.buildJsonObject {
                put("decision", JsonPrimitive(decision))
                put("at", JsonPrimitive(now.toInstant().toString()))
                attribution.forEach { (name, value) -> put(name, value) }
            }
        for (r in mine) {
            BatchRows.update({ (BatchRows.batch eq batchId) and (BatchRows.seq eq r[BatchRows.seq]) }) {
                if (decision != "commit" && r[BatchRows.status] == "staged" && r[BatchRows.error] == null) {
                    it[BatchRows.status] = "skipped"
                    it[BatchRows.error] = RowOutcome.REJECTED
                }
                it[row] = JsonObject((r[BatchRows.row] as? JsonObject).orEmpty() + (DECIDED to evidence))
            }
        }
        val after = BatchRows.selectAll().where { BatchRows.batch eq batchId }.toList()
        val decided = after.filter { it[BatchRows.groupKey] == group }
        val counts =
            decided
                .groupingBy { if (it[BatchRows.status] == "staged") "unknown" else it[BatchRows.status] }
                .eachCount()
        val last = after.none(::undecidedHeld)
        insertProtocol(
            runId,
            ProtocolSection.WRITES,
            kotlinx.serialization.json.buildJsonObject {
                put("event", JsonPrimitive("held-$decision"))
                put("batch", JsonPrimitive(batchId.toString()))
                put("group", group)
                attribution.forEach { (name, value) -> put(name, value) }
                put("rows", JsonPrimitive(decided.size))
                for (name in listOf("applied", "failed", "skipped", "unknown")) {
                    put(name, JsonPrimitive(counts[name] ?: 0))
                }
                put("last", JsonPrimitive(last))
                put("after_seal", JsonPrimitive(true))
            },
            now,
        )
        val by = (attribution["by"] as? JsonPrimitive)?.content
        val terminal =
            if (last) {
                Batches.update({ Batches.id eq batchId }) {
                    it[state] = "committed"
                    it[committedBy] = by
                    it[committedAt] = now
                }
                Runs
                    .updateReturning(terminalColumns, { Runs.id eq runId }) {
                        it[Runs.status] = RunStatus.CLOSED.wire
                        it[endedAt] = now
                    }.single()
                    .toTerminalRun()
            } else {
                null
            }
        return RunTransition(
            HeldDecision(
                batchId.toString(),
                group,
                decision,
                counts["applied"] ?: 0,
                counts["skipped"] ?: 0,
                if (last) RunStatus.CLOSED.wire else RunStatus.of(run[Runs.status]).wire,
                failed = counts["failed"] ?: 0,
                unknown = counts["unknown"] ?: 0,
                by = by,
            ),
            terminal,
        )
    }

    /**
     * S3.5 (D-230 contract 1, ✅R354-A): the run an answer of engine instance [instanceId] for [key] decides — the newest
     * run of [recipe] through [deployment] the engine opened in that instance (`engine_instance_id`, no task: an original
     * engine Open names none), of kind `recipe`, `waiting` or `closed` (a run whose last key was decided), **whose batch
     * holds the group [key]**. Its status is not asked: a decided group replays, an undecided one commits. Null when no
     * run of the instance ever held the key. [key] is compared as jsonb (✅R354-C: the caller sends it verbatim).
     */
    fun originalRunHolding(
        instanceId: String,
        recipe: String,
        deployment: String,
        key: JsonObject,
    ): UUID? =
        transaction {
            exec(
                """
                SELECT r.id FROM automation.runs r
                WHERE r.engine_instance_id = ? AND r.engine_task_id IS NULL AND r.recipe = ? AND r.deployment = ?
                  AND r.kind = '$RUN_KIND_RECIPE' AND r.status IN ('${RunStatus.WAITING.wire}', '${RunStatus.CLOSED.wire}')
                  AND EXISTS (SELECT 1 FROM automation.batch_rows br
                              WHERE br.batch = r.batch_id AND br.group_key IS NOT NULL AND br.group_key = ?::jsonb)
                ORDER BY r.started_at DESC, r.id DESC LIMIT 1
                """.trimIndent(),
                listOf(
                    TextColumnType() to instanceId,
                    TextColumnType() to recipe,
                    TextColumnType() to deployment,
                    TextColumnType() to key.toString(),
                ),
                StatementType.SELECT,
            ) { rs -> if (rs.next()) UUID.fromString(rs.getString(1)) else null }
        }

    /**
     * S3.5 (contract 1): the newest `waiting` run of [recipe] through [deployment] the engine opened in [instanceId]
     * without a task — the run an answer names when it holds no group of the answered key (`no-held-key`).
     */
    fun waitingRun(
        instanceId: String,
        recipe: String,
        deployment: String,
    ): UUID? =
        transaction {
            Runs
                .select(Runs.id)
                .where {
                    (Runs.engineInstanceId eq instanceId) and Runs.engineTaskId.isNull() and
                        (Runs.recipe eq recipe) and (Runs.deployment eq deployment) and
                        (Runs.kind eq RUN_KIND_RECIPE) and (Runs.status eq RunStatus.WAITING.wire)
                }.orderBy(Runs.startedAt to SortOrder.DESC, Runs.id to SortOrder.DESC)
                .limit(1)
                .firstOrNull()
                ?.get(Runs.id)
        }

    /**
     * S3.5 ✅R354-C: the undecided held keys of [runId]'s batch (distinct, in first-row order, at most [limit]) — the
     * `detail.held` of `409 answer-unmatched · no-held-key`, so a key sent with another JSON type shows.
     */
    fun heldKeys(
        runId: UUID,
        limit: Int = 20,
    ): List<JsonObject> =
        transaction {
            exec(
                """
                SELECT k.group_key::text FROM (
                  SELECT br.group_key, min(br.seq) AS first FROM automation.runs r
                  JOIN automation.batch_rows br ON br.batch = r.batch_id
                  WHERE r.id = ?::uuid AND br.group_key IS NOT NULL AND br.row -> '$DECIDED' IS NULL
                    AND NOT (br.status = 'skipped' AND br.error IS NOT DISTINCT FROM '${RowOutcome.SETTLED}')
                  GROUP BY br.group_key) k
                ORDER BY k.first LIMIT $limit
                """.trimIndent(),
                listOf(TextColumnType() to runId.toString()),
                StatementType.SELECT,
            ) { rs -> buildList { while (rs.next()) add(Json.parseToJsonElement(rs.getString(1)).jsonObject) } }
                .orEmpty()
        }

    /**
     * S3.5 (contract 3, Found 2): an answer run's completion, in one transaction — its one `writes` entry ([outcome]:
     * `{ answer: true, original, batch, key, decision, by, applied, skipped, unknown, replayed }`) and `open → closed`.
     * A run already closed answers its recorded entry (a retried completion appends nothing). review-354 F2: a run the
     * sweep abandoned while it decided is closed too when its decision is recorded (a row of [outcome]'s `batch` names it
     * in `decided.answer`) — the rows are the truth; otherwise an abandoned run stays abandoned.
     */
    fun finishAnswer(
        runId: UUID,
        outcome: JsonObject,
    ): JsonObject {
        require(outcome["answer"] == JsonPrimitive(true))
        outermost("finishAnswer")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val row = Runs.selectAll().where { Runs.id eq runId }.single()
            check(row[Runs.kind] == RUN_KIND_ANSWER) { "run $runId is not an answer run" }
            answerEntry(runId)?.let { return@transaction it }
            val from = RunStatus.of(row[Runs.status])
            val reaped = from == RunStatus.ABANDONED && decidedBy(runId, outcome)
            if (from != RunStatus.OPEN && !reaped) throw IllegalRunTransition(runId, from, RunStatus.CLOSED)
            val now = clock.instant().utc()
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.WRITES.wire
                it[seq] = nextSeq(runId, ProtocolSection.WRITES)
                it[payload] = outcome
                it[at] = now
            }
            Runs.update({ Runs.id eq runId }) {
                it[status] = RunStatus.CLOSED.wire
                it[endedAt] = now
                if (reaped) it[error] = null
            }
            outcome
        }
    }

    /** review-354 F7: one held row as a status read needs it ([HELD_ROWS_SQL]). */
    private class HeldRow(
        val group: JsonObject,
        val decided: JsonObject?,
        val undecided: Boolean,
    )

    private fun heldRows(batch: UUID): Map<Int, HeldRow> =
        TransactionManager
            .current()
            .exec(HELD_ROWS_SQL, listOf(TextColumnType() to batch.toString()), StatementType.SELECT) { rs ->
                buildMap {
                    while (rs.next()) {
                        val decided = rs.getString(3)?.let { Json.parseToJsonElement(it) as? JsonObject }
                        val settled = rs.getString(4) == "skipped" && rs.getString(5) == RowOutcome.SETTLED
                        val group = Json.parseToJsonElement(rs.getString(2)).jsonObject
                        put(rs.getInt(1), HeldRow(group, decided, decided == null && !settled))
                    }
                }
            }.orEmpty()

    /** review-354 F2: whether a row of [outcome]'s batch records [runId] as the answer that decided it. */
    private fun decidedBy(
        runId: UUID,
        outcome: JsonObject,
    ): Boolean {
        val batch = (outcome["batch"] as? JsonPrimitive)?.content ?: return false
        return TransactionManager.current().exec(
            "SELECT 1 FROM automation.batch_rows WHERE batch = ?::uuid AND row -> '$DECIDED' ->> 'answer' = ? LIMIT 1",
            listOf(TextColumnType() to batch, TextColumnType() to runId.toString()),
            StatementType.SELECT,
        ) { rs -> rs.next() } == true
    }

    /** S3.5: an answer run's recorded outcome (its `writes` entry with `answer: true`); null for any other run. */
    fun answerOf(runId: UUID): JsonObject? = transaction { answerEntry(runId) }

    private fun answerEntry(runId: UUID): JsonObject? =
        RunProtocol
            .select(RunProtocol.payload)
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.WRITES.wire) }
            .map { it[RunProtocol.payload] as? JsonObject }
            .firstOrNull { it?.get("answer") == JsonPrimitive(true) }

    /**
     * S2.3 `-rev`: what a revert reads — the run's batch (it must be `committed`: `409 batch-not-committed`; a batch
     * already `reverted` is `409 batch-reverted`), its rows with their recorded outcomes and `prior`, the action
     * evidence, and a revert batch an interrupted attempt already journaled (`rev_of` = this batch). Not owner-filtered:
     * the reverter is an operator.
     */
    fun revertState(runId: UUID): RevertState {
        outermost("revertState")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val run = Runs.selectAll().where { Runs.id eq runId }.firstOrNull() ?: throw NoSuchRun(runId)
            val batchId = run[Runs.batchId] ?: throw NoRunBatch(runId)
            when (Batches.selectAll().where { Batches.id eq batchId }.single()[Batches.state]) {
                "committed" -> Unit
                "reverted" -> throw AutomationException(
                    ErrorCode.BATCH_REVERTED,
                    "the run's batch was already reverted",
                )
                else -> throw AutomationException(
                    ErrorCode.BATCH_NOT_COMMITTED,
                    "only a committed batch can be reverted",
                )
            }
            val rev =
                Batches
                    .select(Batches.id)
                    .where { Batches.revOf eq batchId }
                    .firstOrNull()
                    ?.get(Batches.id)
            RevertState(
                runId,
                batchId,
                RunNames(run[Runs.recipe], run[Runs.program], run[Runs.deployment], run[Runs.bundle], run[Runs.runAs]),
                batchPlan(runId, batchId),
                previewActions(runId),
                rev?.let { batchPlan(runId, it) },
                run[Runs.budgetBatch]?.let(Duration::ofMillis) ?: run[Runs.budgetSync]?.let(Duration::ofMillis)
                    ?: defaultBudget,
            )
        }
    }

    /** Journals the revert batch (`preview`, `rev_of` = [original], rows `staged`) once; a retry answers the same one. */
    fun beginRevert(
        runId: UUID,
        original: UUID,
        rows: List<ApplyRow>,
    ): RunBatchPlan {
        outermost("beginRevert")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val existing =
                Batches
                    .select(Batches.id)
                    .where { Batches.revOf eq original }
                    .firstOrNull()
                    ?.get(Batches.id)
            if (existing != null) return@transaction batchPlan(runId, existing)
            val id = UUID.randomUUID()
            Batches.insert {
                it[Batches.id] = id
                it[run] = runId
                it[state] = "preview"
                it[Batches.rows] = rows.size
                it[revOf] = original
            }
            BatchRows.batchInsert(rows, shouldReturnGeneratedValues = false) { item ->
                this[BatchRows.batch] = id
                this[BatchRows.seq] = item.seq
                this[BatchRows.entity] = item.entity
                this[BatchRows.op] = item.op
                this[BatchRows.key] = item.key
                this[BatchRows.row] = item.storedRow()
                this[BatchRows.groupKey] = null
                this[BatchRows.status] = "staged"
            }
            batchPlan(runId, id)
        }
    }

    /**
     * Ends a revert: the revert batch is `committed` by [by], the original `reverted`, and a `writes` entry is appended
     * after the seal (`after_seal: true`; D-110). Answers the revert batch's row counts.
     */
    fun finishRevert(
        runId: UUID,
        original: UUID,
        rev: UUID,
        by: String,
    ): RunBatchPlan {
        outermost("finishRevert")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val now = clock.instant().utc()
            val rows = BatchRows.selectAll().where { BatchRows.batch eq rev }.toList()
            val counts =
                rows
                    .groupingBy {
                        if (it[BatchRows.status] ==
                            "staged"
                        ) {
                            "unknown"
                        } else {
                            it[BatchRows.status]
                        }
                    }.eachCount()
            Batches.update({ Batches.id eq rev }) {
                it[state] = "committed"
                it[committedBy] = by
                it[committedAt] = now
            }
            Batches.update({ Batches.id eq original }) { it[state] = "reverted" }
            RunProtocol.insert {
                it[RunProtocol.run] = runId
                it[section] = ProtocolSection.WRITES.wire
                it[seq] = nextSeq(runId, ProtocolSection.WRITES)
                it[payload] =
                    kotlinx.serialization.json.buildJsonObject {
                        put("event", JsonPrimitive("revert"))
                        put("batch", JsonPrimitive(rev.toString()))
                        put("rev_of", JsonPrimitive(original.toString()))
                        put("by", JsonPrimitive(by))
                        put("rows", JsonPrimitive(rows.size))
                        for (name in listOf("applied", "failed", "skipped", "unknown")) {
                            put(name, JsonPrimitive(counts[name] ?: 0))
                        }
                        put("after_seal", JsonPrimitive(isSealed(runId)))
                    }
                it[at] = now
            }
            batchPlan(runId, rev)
        }
    }

    /**
     * S2.3 `outcome` (Amendment 2026-11-03): appended to the `actions` section; no `deliveries` row. A sealed protocol
     * refuses (`ProtocolSealed`), as every other append does.
     */
    fun appendOutcome(
        runId: UUID,
        subject: String,
        payload: JsonObject,
    ): Int {
        require(subject.isNotBlank())
        transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            Runs.select(Runs.id).where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }.firstOrNull()
                ?: throw NoSuchRun(runId)
        }
        return appendProtocol(runId, ProtocolSection.ACTIONS, payload)
    }

    /** Durable owner/seal fence before touching a local executor, including after resource release/restart. */
    fun checkRunExecution(
        runId: UUID,
        subject: String,
    ) {
        require(subject.isNotBlank())
        outermost("checkRunExecution")
        transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .select(Runs.status, Runs.kind)
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            // S3.5 (contract 4): an answer run decided at Open; there is nothing to evaluate or read.
            if (row[Runs.kind] == RUN_KIND_ANSWER) throw answerRun(runId)
            // Before the seal: an abandoned run that had written is sealed too, and stays `run-abandoned` to its caller.
            if (row[Runs.status] == RunStatus.ABANDONED.wire) {
                throw AutomationException(ErrorCode.RUN_ABANDONED, "the run was abandoned")
            }
            if (row[Runs.status] == RunStatus.CLOSED.wire || isSealed(runId)) throw ProtocolSealed(runId)
            ensureStagingAvailable(runId)
        }
    }

    /**
     * S3.1: a query or typed-action run ends in one transaction — its protocol [entries], the seal, and `closed`
     * (or `failed` with [error], which frees an idempotency key like any failed run). Only an executing run may end.
     */
    fun finishAdHocRun(
        runId: UUID,
        entries: List<Pair<ProtocolSection, JsonElement>>,
        error: JsonElement? = null,
    ) {
        outermost("finishAdHocRun")
        val terminal =
            transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                lockRun(runId)
                val from = RunStatus.of(Runs.select(Runs.status).where { Runs.id eq runId }.single()[Runs.status])
                val to = if (error == null) RunStatus.CLOSED else RunStatus.FAILED
                if (from !in setOf(RunStatus.OPEN, RunStatus.RUNNING)) throw IllegalRunTransition(runId, from, to)
                if (isSealed(runId)) throw ProtocolSealed(runId)
                val now = clock.instant().utc()
                (entries + (ProtocolSection.AUTOMATION to SEALED)).forEach { (section, payload) ->
                    val seq = nextSeq(runId, section)
                    RunProtocol.insert {
                        it[run] = runId
                        it[RunProtocol.section] = section.wire
                        it[RunProtocol.seq] = seq
                        it[RunProtocol.payload] = payload
                        it[at] = now
                    }
                }
                Runs
                    .updateReturning(terminalColumns, { Runs.id eq runId }) {
                        it[status] = to.wire
                        it[endedAt] = now
                        if (error != null) it[Runs.error] = error
                    }.single()
                    .toTerminalRun()
            }
        observeTerminal(terminal)
    }

    /** One uniqueness decision, terminal run and sealed protocol in the same transaction. */
    internal fun importOfflineRun(imported: OfflineRunImport): Boolean {
        outermost("importOfflineRun")
        return transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            val id = UUID.randomUUID()
            val claimed =
                RunImportKeys.insertIgnore {
                    it[uploaderSubject] = imported.uploaderSubject
                    it[deploymentIdentity] = imported.deploymentIdentity
                    it[externalId] = imported.externalId
                    it[payloadDigest] = imported.digest
                    it[run] = id
                }
            if (claimed.insertedCount == 0) {
                // A concurrent INSERT winner is visible to this next statement at READ COMMITTED.
                return@transaction RunImportKeys
                    .select(RunImportKeys.payloadDigest)
                    .where {
                        (RunImportKeys.uploaderSubject eq imported.uploaderSubject) and
                            (RunImportKeys.deploymentIdentity eq imported.deploymentIdentity) and
                            (RunImportKeys.externalId eq imported.externalId)
                    }.single()[RunImportKeys.payloadDigest] == imported.digest
            }
            val now = clock.instant()
            insertRun(
                RunOpen(
                    recipe = imported.recipe,
                    program = imported.program,
                    deployment = imported.deployment,
                    bundle = imported.bundle,
                    asOf = imported.asOf,
                    caller = imported.uploaderPrincipal,
                    governed = false,
                    kind = RUN_KIND_IMPORT,
                    callerSubject = imported.uploaderSubject,
                ),
                now,
                id,
            )
            insertProtocol(id, ProtocolSection.AUTOMATION, imported.evidence, now.utc())
            insertProtocol(id, ProtocolSection.AUTOMATION, SEALED, now.utc())
            Runs.update({ Runs.id eq id }) {
                it[status] = RunStatus.CLOSED.wire
                it[endedAt] = now.utc()
            }
            true
        }
    }

    /**
     * S3.1 T4 `GET /automation/runs`: [subject]'s runs, newest first (`started_at`, then id), after the [before]
     * cursor and strictly after [since]; [status] null = every status.
     */
    fun listRuns(
        subject: String,
        deployment: String? = null,
        status: RunStatus? = null,
        kind: String? = null,
        since: Instant? = null,
        before: Pair<Instant, UUID>? = null,
        limit: Int = 100,
    ): List<RunListing> {
        require(subject.isNotBlank())
        // The route's public cap plus its one look-ahead row (review-273 F1).
        require(limit in 1..MAX_RUNS_PAGE + 1)
        return transaction {
            Runs
                .selectAll()
                .where {
                    var cond: org.jetbrains.exposed.v1.core.Op<Boolean> = Runs.callerSubject eq subject
                    if (deployment != null) cond = cond and (Runs.deployment eq deployment)
                    if (status != null) cond = cond and (Runs.status eq status.wire)
                    if (kind != null) cond = cond and (Runs.kind eq kind)
                    if (since != null) cond = cond and (Runs.startedAt greater since.utc())
                    if (before != null) {
                        val (at, id) = before
                        cond = cond and
                            ((Runs.startedAt less at.utc()) or ((Runs.startedAt eq at.utc()) and (Runs.id less id)))
                    }
                    cond
                }.orderBy(Runs.startedAt to SortOrder.DESC, Runs.id to SortOrder.DESC)
                .limit(limit)
                .map { row ->
                    RunListing(
                        id = row[Runs.id],
                        kind = row[Runs.kind],
                        subject = row[Runs.recipe],
                        program = row[Runs.program],
                        deployment = row[Runs.deployment],
                        status = RunStatus.of(row[Runs.status]),
                        origin = row[Runs.origin],
                        dryRun = row[Runs.dryRun],
                        startedAt = row[Runs.startedAt].toInstant(),
                        endedAt = row[Runs.endedAt]?.toInstant(),
                        protocolRef = row[Runs.protocolRef] ?: "/automation/runs/${row[Runs.id]}/protocol",
                        error = (row[Runs.error] as? JsonObject)?.get("code")?.let { (it as? JsonPrimitive)?.content },
                    )
                }
        }
    }

    /** The readiness probe's question: does the ledger's database answer? */
    fun ping(): Boolean =
        runCatching {
            transaction {
                maxAttempts = 1
                exec("SELECT 1") { it.next() } == true
            }
        }.getOrDefault(false)

    /** The D-72 health count: runs the clock abandoned. */
    fun countAbandoned(): Long =
        transaction {
            Runs.selectAll().where { Runs.status eq RunStatus.ABANDONED.wire }.count()
        }

    /**
     * D-46's clock sweep, including runs without an idempotency key. Only OPEN/RUNNING/EVALUATED can expire;
     * WAITING belongs to its tasks (D-97). The strict boundary and [runBudget] (an `on_event` run by its sync
     * budget, any other by its batch budget, D-192) match claimRun.
     *
     * Locks and updates commit together. Concurrent pods skip each other's locked rows, and a close/waiting
     * transition holding the row wins before the next sweep. Counters run only after commit. The caller must
     * separately reap local abandoned sessions, including runs abandoned by another pod or by claimRun.
     */
    fun abandonExpiredRuns(limit: Int = 100): List<UUID> {
        require(limit in 1..1000) { "abandonment sweep limit must be in 1..1000" }
        outermost("abandonExpiredRuns")
        val expired =
            transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                val now = clock.instant()
                // Numeric elapsed milliseconds avoid floating-point rounding at the strict grace boundary.
                val ids =
                    exec(
                        """
                        SELECT id FROM automation.runs
                        WHERE status IN ('open', 'running', 'evaluated')
                          -- A verified expiry is linked to its original approval and retries only this hold run.
                          AND NOT (kind = '$RUN_KIND_PERFORM' AND engine_task_id IS NOT NULL)
                          -- A workflow run ends by its own deadline, in the workflow engine.
                          AND kind <> '$RUN_KIND_WORKFLOW'
                          AND EXTRACT(EPOCH FROM (?::timestamptz - started_at)) * 1000
                              > (CASE WHEN mode = ? THEN COALESCE(budget_sync, budget_batch, ?)
                                      ELSE COALESCE(budget_batch, budget_sync, ?) END)::numeric + ?
                        ORDER BY started_at, id LIMIT ? FOR UPDATE SKIP LOCKED
                        """.trimIndent(),
                        listOf(
                            TextColumnType() to now.utc().toString(),
                            TextColumnType() to ON_EVENT_MODE,
                            LongColumnType() to defaultBudget.toMillis(),
                            LongColumnType() to defaultBudget.toMillis(),
                            LongColumnType() to IdempotencyPolicy.GRACE.toMillis(),
                            IntegerColumnType() to limit,
                        ),
                        StatementType.SELECT,
                    ) { rs ->
                        buildList<UUID> {
                            while (rs.next()) add(rs.getObject("id", UUID::class.java))
                        }
                    } ?: error("abandonment sweep answered no result")
                if (ids.isEmpty()) return@transaction emptyList<AbandonedRun>()
                val updated = abandonLocked(ids, now)
                ids.map(updated::getValue)
            }
        expired.forEach { observeAbandoned(it, "deadline") }
        return expired.map { it.id }
    }

    /** Marks [ids] abandoned and seals what they wrote. The caller holds every run row (READ COMMITTED). */
    private fun abandonLocked(
        ids: List<UUID>,
        now: Instant,
    ): Map<UUID, AbandonedRun> {
        val writes = sealAbandonedWrites(ids, now.utc())
        return Runs
            .updateReturning(terminalColumns + Runs.dryRun, { Runs.id inList ids }) {
                it[status] = RunStatus.ABANDONED.wire
                it[endedAt] = now.utc()
                it[error] = JsonObject(mapOf("code" to JsonPrimitive("run-abandoned")))
            }.associate {
                val id = it[Runs.id]
                id to AbandonedRun(id, it.toTerminalRun(), it[Runs.dryRun], writes[id])
            }
    }

    /**
     * An abandoned wet run may already have written: its rows went out, then the close missed the deadline. Such a run
     * gets one final `writes` entry (`deadline-exceeded`, counted as the committed close counts), a closure and the
     * seal. A run that sent nothing, a dry run and a run without a batch keep their protocol as it is.
     *
     * The entry is a snapshot at the abandonment. The batch stays `preview`, the watermark does not advance, and an
     * `on_route` protocol is kept, unlike at a close: these writes must stay visible. Nothing here refuses, so one
     * unusual batch never holds up the other runs of a sweep. Answers the entries it sealed, by run.
     */
    private fun sealAbandonedWrites(
        ids: List<UUID>,
        now: OffsetDateTime,
    ): Map<UUID, JsonObject> {
        val batches =
            Runs
                .select(Runs.id, Runs.batchId)
                .where { (Runs.id inList ids) and (Runs.dryRun eq false) and Runs.batchId.isNotNull() }
                .associate { requireNotNull(it[Runs.batchId]) to it[Runs.id] }
        if (batches.isEmpty()) return emptyMap()
        val sent =
            BatchRows
                .select(BatchRows.batch)
                .where {
                    (BatchRows.batch inList batches.keys) and
                        (
                            (BatchRows.status eq "applied") or
                                ((BatchRows.status eq "staged") and BatchRows.error.isNotNull())
                        )
                }.withDistinct()
                .map { it[BatchRows.batch] }
        val entries = mutableMapOf<UUID, JsonObject>()
        for (batch in sent) {
            val runId = batches.getValue(batch)
            if (isSealed(runId)) continue
            val all = BatchRows.selectAll().where { BatchRows.batch eq batch }.toList()
            val held = all.filter { undecidedHeld(it) && neverSent(it) }
            val entry = finalWrites("abandoned", "deadline-exceeded", batch, all, held, countUnsent = true)
            insertProtocol(runId, ProtocolSection.WRITES, entry, now)
            insertClosure(runId, batch, "abandoned", dryRun = false, now)
            entries[runId] = entry
        }
        return entries
    }

    /**
     * Owner-filtered repeatable-read snapshot: status and its immutable decision cannot straddle a commit.
     * Terminal/expired runs remain observable, without a current bundle, local promise or execution budget.
     * Task/delivery/action projections arrive with their lifecycle implementations.
     */
    fun readRunProgress(
        runId: UUID,
        subject: String,
    ): RunProgress {
        require(subject.isNotBlank())
        outermost("readRunProgress")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .selectAll()
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            val result = readDecision(runId)
            val guards = result?.guards.orEmpty()
            val error = row[Runs.error]
            val refused =
                row[Runs.refusedIsland]?.let { island ->
                    val code = ((error as? JsonObject)?.get("code") as? JsonPrimitive)?.content
                    val endedAt = row[Runs.endedAt]?.toInstant()
                    if (code != null && endedAt != null && endedAt.plus(protocolHistory).isAfter(clock.instant())) {
                        GuardResult(code, island, "refused")
                    } else {
                        null
                    }
                }
            // S3.5 (contract 4): per held row, its group and decision; the batch's undecided held rows. review-354 F7:
            // only the held rows are read (the partial index `batch_rows_held`); an unheld batch reads none.
            val heldRows = row[Runs.batchId]?.let(::heldRows).orEmpty()
            val batch =
                row[Runs.batchId]?.let { id ->
                    val b = Batches.selectAll().where { (Batches.id eq id) and (Batches.run eq runId) }.single()
                    RunBatch(
                        id.toString(),
                        b[Batches.state],
                        b[Batches.rows],
                        held = heldRows.takeIf { it.isNotEmpty() }?.values?.count { it.undecided },
                    )
                }
            RunProgress(
                runId = runId.toString(),
                status = row[Runs.status],
                kind = row[Runs.kind],
                answer =
                    answerEntry(runId)?.let {
                        DECISION_JSON.decodeFromJsonElement<org.tatrman.automation.runner.AnswerOutcome>(it)
                    },
                verdict = result?.verdict,
                guards =
                    if (refused == null) {
                        guards
                    } else {
                        (guards.filterNot { it.code == refused.code && it.island == refused.island } + refused)
                            .sortedWith(guardResultOrder)
                    },
                warnings = result?.warnings.orEmpty(),
                routeHistory = if (row.isSealedRecipeRun()) routeHistory(row) else null,
                mode = result?.mode,
                protocolRef = row[Runs.protocolRef] ?: "/automation/runs/$runId/protocol",
                recipe = row[Runs.recipe],
                program = row[Runs.program],
                deployment = row[Runs.deployment],
                runAs = row[Runs.runAs],
                author = row[Runs.author],
                asOf = row[Runs.asOf]?.toInstant()?.toString(),
                bundle = row[Runs.bundle],
                fingerprints =
                    RunFingerprints(
                        row[Runs.fpText],
                        row[Runs.fpValues],
                        row[Runs.fpProgram],
                        row[Runs.fpDeployment],
                        row[Runs.modelFp],
                    ),
                dryRun = row[Runs.dryRun],
                replayOf = row[Runs.replayOf]?.toString(),
                startedAt = row[Runs.startedAt].toInstant().toString(),
                endedAt = row[Runs.endedAt]?.toInstant()?.toString(),
                error = error,
                batch = batch,
                actions =
                    previewActions(runId).map { action ->
                        // review-354 F8: the action's own key's group only (an obligation row shared with another key
                        // carries the first key's group), and only once all of those rows are decided.
                        val own = action.batchRows.mapNotNull { heldRows[it] }.filter { it.group == action.key }
                        val decided = own.takeIf { o -> o.isNotEmpty() && o.all { it.decided != null } }
                        action.copy(decided = decided?.first()?.decided)
                    },
            )
        }
    }

    /** An unavailable page stays an error. Only an authorized status GET discloses why. */
    internal fun readHistoricalRoute(
        runId: UUID,
        subject: String,
        name: String,
        paging: () -> Pair<Int, Int>,
    ): HistoricalRoutePage? {
        require(subject.isNotBlank())
        outermost("readHistoricalRoute")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val run =
                Runs
                    .select(Runs.status, Runs.kind, Runs.routeHistory, Runs.endedAt)
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            if (!run.isSealedRecipeRun()) return@transaction null
            if (routeHistory(run) != RouteHistoryAvailability.AVAILABLE) throw ProtocolSealed(runId)

            // The recorded decision is the pinned route allow-list, including routes with zero rows.
            val route =
                checkNotNull(readDecision(runId)) { "route history has no decision" }.verdict.routes[name]
                    ?: throw AutomationException(ErrorCode.BAD_REQUEST, "unknown route")
            val (offset, limit) = paging()
            val rows =
                RunRouteRows
                    .select(RunRouteRows.ordinal, RunRouteRows.payload)
                    .where {
                        (RunRouteRows.run eq runId) and (RunRouteRows.route eq name) and
                            (RunRouteRows.ordinal greaterEq offset)
                    }.orderBy(RunRouteRows.ordinal, SortOrder.ASC)
                    .limit(limit)
                    .mapIndexed { index, row ->
                        check(row[RunRouteRows.ordinal] == offset + index) { "route history has a missing row" }
                        Json.parseToJsonElement(row[RunRouteRows.payload]).jsonObject
                    }
            check(rows.size.toLong() == minOf((route.rowCount - offset).coerceAtLeast(0), limit.toLong())) {
                "route history differs from the decision"
            }
            HistoricalRoutePage(rows, route.rowCount)
        }
    }

    /** Wet close seals and releases the executor before pending approval groups settle. */
    private fun ResultRow.isSealedRecipeRun(): Boolean =
        this[Runs.kind] == RUN_KIND_RECIPE &&
            (this[Runs.status] == RunStatus.WAITING.wire || this[Runs.status] == RunStatus.CLOSED.wire)

    private fun routeHistory(run: ResultRow): RouteHistoryAvailability =
        when (run[Runs.routeHistory]) {
            RouteHistoryAvailability.SUPPRESSED.wire -> RouteHistoryAvailability.SUPPRESSED
            RouteHistoryAvailability.EXPIRED.wire -> RouteHistoryAvailability.EXPIRED
            RouteHistoryAvailability.AVAILABLE.wire ->
                if (run[Runs.status] == RunStatus.WAITING.wire ||
                    requireNotNull(run[Runs.endedAt]).toInstant().plus(protocolHistory).isAfter(clock.instant())
                ) {
                    RouteHistoryAvailability.AVAILABLE
                } else {
                    RouteHistoryAvailability.EXPIRED
                }
            else -> RouteHistoryAvailability.UNRECORDED
        }

    private fun readDecision(runId: UUID): EvaluationResult? {
        val decisions =
            RunProtocol
                .select(RunProtocol.payload)
                .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.DECISION.wire) }
                .toList()
        check(decisions.size <= 1) { "a run must have at most one decision" }
        return decisions.singleOrNull()?.let {
            DECISION_JSON.decodeFromJsonElement<EvaluationResult>(
                it[RunProtocol.payload],
            )
        }
    }

    fun findRun(id: UUID): RunRecord? =
        transaction {
            Runs.selectAll().where { Runs.id eq id }.firstOrNull()?.let { row ->
                RunRecord(
                    id,
                    RunOpen(
                        recipe = row[Runs.recipe],
                        program = row[Runs.program],
                        deployment = row[Runs.deployment],
                        bundle = row[Runs.bundle],
                        fpText = row[Runs.fpText],
                        fpValues = row[Runs.fpValues],
                        fpProgram = row[Runs.fpProgram],
                        fpDeployment = row[Runs.fpDeployment],
                        modelFp = row[Runs.modelFp],
                        port = row[Runs.port],
                        asOf = row[Runs.asOf]?.toInstant(),
                        author = row[Runs.author],
                        runAs = row[Runs.runAs],
                        caller = row[Runs.caller],
                        callerSubject = row[Runs.callerSubject],
                        origin = row[Runs.origin],
                        dryRun = row[Runs.dryRun],
                        governed = row[Runs.governance] == "governed",
                        idempotencyKey = row[Runs.idempotencyKey],
                        replayOf = row[Runs.replayOf],
                        budgetSync = row[Runs.budgetSync]?.let(Duration::ofMillis),
                        budgetBatch = row[Runs.budgetBatch]?.let(Duration::ofMillis),
                        mode = row[Runs.mode],
                        kind = row[Runs.kind],
                        engine =
                            row[Runs.engineInstanceId]?.let { instance ->
                                EngineColumns(
                                    instance,
                                    row[Runs.businessKey] ?: "",
                                    row[Runs.engineDeploymentId] ?: "",
                                    row[Runs.engineTaskId],
                                    row[Runs.assertedPerson],
                                    row[Runs.personVerified],
                                )
                            },
                    ),
                    RunStatus.of(row[Runs.status]),
                    row[Runs.protocolRef],
                )
            }
        }

    /** Records a staged island output; a late worker cannot publish after abandonment/close/failure/sealing. */
    fun putOutput(output: RunOutput) = recordOutput(output, null)

    fun putOutput(
        output: RunOutput,
        execution: IslandExecution,
    ) {
        require(execution.kind == "output" && execution.name == output.island && execution.port == output.port)
        require(execution.rows == output.rows && execution.bytes == output.bytes)
        recordOutput(output, execution)
    }

    private fun recordOutput(
        output: RunOutput,
        execution: IslandExecution?,
    ) {
        outermost("putOutput")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(output.run)
            val from = RunStatus.of(Runs.select(Runs.status).where { Runs.id eq output.run }.single()[Runs.status])
            if (from !in setOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED)) {
                throw IllegalRunTransition(output.run, from, RunStatus.RUNNING)
            }
            if (isSealed(output.run)) throw ProtocolSealed(output.run)
            ensureStagingAvailable(output.run)
            ensureRunBudget(output.run, defaultBudget, clock)
            val existing =
                RunOutputs
                    .selectAll()
                    .where {
                        (RunOutputs.run eq output.run) and (RunOutputs.island eq output.island) and
                            (RunOutputs.port eq output.port)
                    }.firstOrNull()
            if (execution != null) appendExecution(output.run, execution)
            if (existing != null) {
                check(
                    existing[RunOutputs.sha256] == output.sha256 &&
                        existing[RunOutputs.rows] == output.rows &&
                        existing[RunOutputs.bytes] == output.bytes &&
                        existing[RunOutputs.path] == output.path &&
                        existing[RunOutputs.releasedAt] == null,
                ) { "a staged output cannot change within one pinned run" }
            } else {
                RunOutputs.insert {
                    it[run] = output.run
                    it[island] = output.island
                    it[port] = output.port
                    it[rows] = output.rows
                    it[bytes] = output.bytes
                    it[path] = output.path
                    it[sha256] = output.sha256
                }
            }
        }
    }

    /** Successful shared-part evidence: immutable by (kind, name, port), fenced by status, seal and budget. */
    fun recordExecution(
        runId: UUID,
        execution: IslandExecution,
    ) {
        require(execution.kind == "part") { "output evidence must commit with its output row" }
        outermost("recordExecution")
        transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
            lockRun(runId)
            val from = RunStatus.of(Runs.select(Runs.status).where { Runs.id eq runId }.single()[Runs.status])
            if (from !in setOf(RunStatus.OPEN, RunStatus.RUNNING, RunStatus.EVALUATED)) {
                throw IllegalRunTransition(runId, from, RunStatus.RUNNING)
            }
            if (isSealed(runId)) throw ProtocolSealed(runId)
            ensureStagingAvailable(runId)
            ensureRunBudget(runId, defaultBudget, clock)
            appendExecution(runId, execution)
        }
    }

    /** Authorizes the GET using only run metadata. Internal evidence readers use [readProtocol] directly. */
    internal fun isProtocolGetExpired(
        runId: UUID,
        subject: String,
    ): Boolean {
        require(subject.isNotBlank())
        outermost("isProtocolGetExpired")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .select(Runs.status, Runs.endedAt)
                    .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            val endedAt = row[Runs.endedAt]?.toInstant()
            val now = clock.instant()
            RunStatus.of(row[Runs.status]).terminal && endedAt != null && !now.isBefore(endedAt.plus(protocolHistory))
        }
    }

    /**
     * One consistent snapshot, including authorization. Unknown/other/legacy subjects answer the same failure;
     * neither the current bundle nor a live executor is needed. Only the configured verifier supplies subject.
     */
    fun readProtocol(
        runId: UUID,
        subject: String,
    ): ProtocolDocument {
        require(subject.isNotBlank())
        outermost("readProtocol")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            Runs
                .select(Runs.id)
                .where { (Runs.id eq runId) and (Runs.callerSubject eq subject) }
                .firstOrNull() ?: throw NoSuchRun(runId)
            val rows =
                RunProtocol
                    .selectAll()
                    .where { RunProtocol.run eq runId }
                    .orderBy(RunProtocol.seq to SortOrder.ASC)
                    .toList()
            ProtocolDocument(
                runId.toString(),
                ProtocolSection.entries.associate { section ->
                    section.wire to
                        rows.filter { it[RunProtocol.section] == section.wire }.map { row ->
                            val seq = row[RunProtocol.seq]
                            val payload = row[RunProtocol.payload]
                            val opening = section == ProtocolSection.AUTOMATION && seq == 1
                            ProtocolEntry(
                                seq,
                                row[RunProtocol.at].toInstant().toString(),
                                if (opening) restoreOpeningParameters(payload) else payload,
                            )
                        }
                },
            )
        }
    }

    // jsonb coerces JSON numbers to PostgreSQL numeric. Store the parameter object as JSON text to preserve
    // the full range of the recipe bindings and restore the typed object for authorized protocol reads.
    private fun storeOpeningParameters(payload: JsonElement): JsonElement {
        val opening = payload as? JsonObject ?: return payload
        val parameters = opening["effectiveParameters"] as? JsonObject ?: return payload
        return JsonObject(opening + ("effectiveParameters" to JsonPrimitive(parameters.toString())))
    }

    private fun restoreOpeningParameters(payload: JsonElement): JsonElement {
        val opening = payload as? JsonObject ?: return payload
        val stored = (opening["effectiveParameters"] as? JsonPrimitive)?.takeIf { it.isString } ?: return payload
        val parameters = exactNumbers(Json.parseToJsonElement(stored.content)).jsonObject
        return JsonObject(opening + ("effectiveParameters" to parameters))
    }

    /** Called only while holding the run row, in the step/output transaction. */
    private fun appendExecution(
        runId: UUID,
        execution: IslandExecution,
    ) {
        val payload = Json.encodeToJsonElement(execution)
        val entries =
            RunProtocol
                .selectAll()
                .where {
                    (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.ISLANDS.wire)
                }.toList()
        val existing =
            entries.firstOrNull { row ->
                val value = row[RunProtocol.payload] as? JsonObject
                value?.get("kind") == JsonPrimitive(execution.kind) &&
                    value["name"] == JsonPrimitive(execution.name) &&
                    value["port"] == (execution.port?.let(::JsonPrimitive))
            }
        if (existing != null) {
            check(
                sameJson(existing[RunProtocol.payload], payload),
            ) { "a pinned run's execution evidence cannot change" }
            return
        }
        RunProtocol.insert {
            it[run] = runId
            it[section] = ProtocolSection.ISLANDS.wire
            it[seq] = nextSeq(runId, ProtocolSection.ISLANDS)
            it[RunProtocol.payload] = payload
            it[at] = clock.instant().utc()
        }
    }

    private fun insertRun(
        open: RunOpen,
        now: Instant,
        runId: UUID = UUID.randomUUID(),
    ): UUID {
        Runs.insert {
            it[id] = runId
            it[recipe] = open.recipe
            it[program] = open.program
            it[deployment] = open.deployment
            it[bundle] = open.bundle
            it[fpText] = open.fpText
            it[fpValues] = open.fpValues
            it[fpProgram] = open.fpProgram
            it[fpDeployment] = open.fpDeployment
            it[modelFp] = open.modelFp
            it[port] = open.port
            it[asOf] = open.asOf?.utc()
            it[author] = open.author
            it[runAs] = open.runAs
            it[caller] = open.caller
            it[callerSubject] = open.callerSubject
            it[origin] = open.origin
            it[status] = RunStatus.OPEN.wire
            it[dryRun] = open.dryRun
            it[governance] = if (open.governed) "governed" else "ungoverned"
            it[idempotencyKey] = open.idempotencyKey
            it[replayOf] = open.replayOf
            it[startedAt] = now.utc()
            it[budgetSync] = open.budgetSync?.toMillis()
            it[budgetBatch] = open.budgetBatch?.toMillis()
            it[mode] = open.mode
            it[kind] = open.kind
            open.engine?.let { e ->
                it[engineInstanceId] = e.instanceId
                it[businessKey] = e.businessKey
                it[engineDeploymentId] = e.deploymentId
                it[engineTaskId] = e.taskId
                it[assertedPerson] = e.assertedPerson
                it[personVerified] = e.personVerified
            }
        }
        open.openingProtocol?.let { payload ->
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.AUTOMATION.wire
                it[seq] = 1
                it[RunProtocol.payload] = storeOpeningParameters(payload)
                it[at] = now.utc()
            }
        }
        open.identityProtocol?.let { payload ->
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.PEOPLE.wire
                it[seq] = 1
                it[RunProtocol.payload] = payload
                it[at] = now.utc()
            }
        }
        return runId
    }

    private fun outermost(operation: String) =
        check(TransactionManager.currentOrNull() == null) {
            "Ledger.$operation runs in a transaction of its own; called inside another, its retry and isolation " +
                "would not apply"
        }

    private fun lockRun(runId: UUID) {
        Runs
            .select(Runs.id)
            .where { Runs.id eq runId }
            .forUpdate()
            .firstOrNull() ?: throw NoSuchRun(runId)
    }

    private fun isSealed(runId: UUID): Boolean =
        RunProtocol
            .select(RunProtocol.payload)
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.AUTOMATION.wire) }
            .orderBy(RunProtocol.seq, SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.let { ((it[RunProtocol.payload] as? JsonObject)?.get("sealed") as? JsonPrimitive)?.booleanOrNull == true }
            ?: false

    private fun nextSeq(
        runId: UUID,
        section: ProtocolSection,
    ): Int =
        RunProtocol
            .select(RunProtocol.seq)
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq section.wire) }
            .orderBy(RunProtocol.seq, SortOrder.DESC)
            .limit(1)
            .firstOrNull()
            ?.let { it[RunProtocol.seq] + 1 }
            ?: 1

    private fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

    companion object {
        private val DECISION_JSON = Json { ignoreUnknownKeys = true }

        const val CLAIM_ATTEMPTS = 3

        /** `GET /automation/runs`' largest page (S3.1 T4); [listRuns] reads one more row to know a next page exists. */
        const val MAX_RUNS_PAGE = 500

        /**
         * S3.5 review-354 F7: a batch's held rows only (`group_key` set, through the partial index `batch_rows_held`) —
         * each with its seq, group, decision (the `decided` evidence) and outcome. An unheld batch reads no row.
         */
        const val HELD_ROWS_SQL =
            "SELECT seq, group_key::text, (row -> 'decided')::text, status, error FROM automation.batch_rows " +
                "WHERE batch = ?::uuid AND group_key IS NOT NULL ORDER BY seq"

        private val FREE_STATUSES = RunStatus.entries.filter { it.freesKey }.map { it.wire }
        private val SEALED = JsonObject(mapOf("sealed" to JsonPrimitive(true)))

        /** The totals of a final `writes` entry that the log line of an abandoned run repeats. */
        private val LOGGED_WRITES = listOf("rows", "applied", "failed", "skipped", "unknown", "unsent", "held")
    }
}
