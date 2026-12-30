// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.updateReturning
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.databaseError
import org.tatrman.automation.runner.BatchRowStatus
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.EvaluationResult
import org.tatrman.automation.runner.GuardResult
import org.tatrman.automation.runner.RouteHistoryAvailability
import org.tatrman.automation.runner.RunBatchPlan
import org.tatrman.automation.runner.RunProgress
import org.tatrman.automation.runner.RunFingerprints
import org.tatrman.automation.runner.RunBatch
import org.tatrman.automation.runner.guardResultOrder
import org.tatrman.automation.writer.ApplyRow
import org.tatrman.automation.writer.ApplyRow.Companion.DECIDED
import org.tatrman.automation.writer.ApplyRow.Companion.HISTORY_AT
import org.tatrman.automation.writer.ApplyRow.Companion.HISTORY_OUTCOME
import org.tatrman.automation.sqlState
import org.slf4j.LoggerFactory
import org.tatrman.automation.writer.RowOutcome
import org.tatrman.automation.protocol.ProtocolDocument
import org.tatrman.automation.protocol.ProtocolEntry
import org.tatrman.automation.protocol.IslandExecution
import java.sql.Connection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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

/** The sections of a workflow run's document, in its order. */
enum class WorkflowSection(
    val wire: String,
) {
    REQUEST("request"),
    ADMISSION("admission"),
    CANCEL("cancel"),
    PINS("pins"),
    STEP("step"),
    RESULT("result"),
    ADDENDUM("addendum"),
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

/** One call outside any workflow: of a modeled operation, and of a procedure that no model names. */
const val RUN_KIND_CALL = "call"
const val RUN_KIND_RAW = "raw"

/** The runs that the workflow engine takes through their steps. Each ends by its own deadline, there. */
val ENGINE_RUN_KINDS = listOf(RUN_KIND_WORKFLOW, RUN_KIND_CALL, RUN_KIND_RAW)

/** The same as SQL. */
val ENGINE_RUN_KINDS_SQL = ENGINE_RUN_KINDS.joinToString(", ", "(", ")") { "'$it'" }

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

class ProtocolSealed(
    val runId: UUID,
) : RuntimeException("the protocol of run `$runId` is sealed (D-110)")

/**
 * The ledger (AU contracts §2): the runs that a caller opens and closes in one call, the reads of every run, and the
 * upkeep of what older versions left. A workflow run writes its own journal.
 *
 * Each operation is one Exposed transaction on the default database (the one [shared.libs.db.common.
 * DatabaseConnection] connected). [defaultBudget] is the batch budget a run without its own is held to
 * (`automation.budgets.batchDefault`). [abandoned] counts each run the clock or a claim abandons
 * (`automation_abandoned_total`, §10).
 *
 * The claim, the abandonment sweep and the purges require an outermost transaction: inside a caller's `transaction {}` Exposed would join the outer one, and their retry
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
            // A claim that abandons the key's stale run counts that run's rows after taking its lock: it must see what
            // committed before it.
            transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                maxAttempts = CLAIM_ATTEMPTS
                abandonedRun = null
                val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
                val key =
                    open.idempotencyKey ?: return@transaction Claim.Claimed(insertRun(open, now), startedAt = now)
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
                    ClaimDecision.Open -> Claim.Claimed(insertRun(open, now), startedAt = now)
                    // D-195 (D): a replay and a live handle answer the dryRun the holder's row stored, like a new claim.
                    is ClaimDecision.Replay -> Claim.Replay(decision.runId, dryRun = decision.dryRun)
                    is ClaimDecision.Wait -> Claim.Running(decision.runId, decision.status, dryRun = decision.dryRun)
                    is ClaimDecision.AbandonThenOpen -> {
                        abandonedRun = abandonLocked(listOf(decision.runId), now).getValue(decision.runId)
                        Claim.Claimed(insertRun(open, now), abandoned = decision.runId, startedAt = now)
                    }
                }
            }
        abandonedRun?.let { observeAbandoned(it, "key-reclaimed") }
        return claim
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
                )
            }
        return RunBatchPlan(id.toString(), runId.toString(), rows, mode, statuses)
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

    /** One protocol entry at the section's next seq; the caller holds the run row (READ COMMITTED). */
    private fun insertProtocol(
        runId: UUID,
        section: ProtocolSection,
        payload: JsonElement,
        at: java.time.OffsetDateTime,
    ) {
        val seq = nextSeq(runId, section)
        RunProtocol.insert {
            it[run] = runId
            it[RunProtocol.section] = section.wire
            it[RunProtocol.seq] = seq
            it[RunProtocol.payload] = payload
            it[RunProtocol.at] = at
        }
    }

    /** A row no request ever carried: still `staged`, without an in-flight or unknown mark. */
    private fun neverSent(r: ResultRow): Boolean = r[BatchRows.status] == "staged" && r[BatchRows.error] == null

    /**
     * The final `writes` entry of an abandoned wet run's batch: every row but the [held] ones by outcome, overall and
     * per entity, with the `state_history` sub-outcomes apart. Held rows are counted on their own, with their groups.
     * Rows that never left are `unsent`, so the counts add up to `rows`. An unanswered history request (`pending`)
     * counts as `unknown`.
     */
    private fun finalWrites(
        batchId: UUID,
        all: List<ResultRow>,
        held: List<ResultRow>,
    ): JsonObject {
        val rows = all - held.toSet()
        val buckets = listOf("applied", "failed", "skipped", "unknown", "unsent")

        fun bucket(r: ResultRow): String =
            when {
                neverSent(r) -> "unsent"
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
            put("event", JsonPrimitive("abandoned"))
            put("batch", JsonPrimitive(batchId.toString()))
            put("state", JsonPrimitive("deadline-exceeded"))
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

    /** The closure entry of an abandoned wet run and the seal after it, in `automation`. */
    private fun insertClosure(
        runId: UUID,
        batchId: UUID,
        now: OffsetDateTime,
    ) {
        val closure =
            kotlinx.serialization.json.buildJsonObject {
                put("event", JsonPrimitive("abandoned"))
                put("status", JsonPrimitive("abandoned"))
                put("dryRun", JsonPrimitive(false))
                put("batch", JsonPrimitive(batchId.toString()))
            }
        insertProtocol(runId, ProtocolSection.AUTOMATION, closure, now)
        insertProtocol(runId, ProtocolSection.AUTOMATION, SEALED, now)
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

    private fun groupRows(
        batch: UUID,
        group: JsonObject,
    ): List<org.jetbrains.exposed.v1.core.ResultRow> =
        BatchRows
            .selectAll()
            .where { BatchRows.batch eq batch }
            .orderBy(BatchRows.seq to SortOrder.ASC)
            .filter { it[BatchRows.groupKey] == group }

    /** Rejects one held group. The caller holds the run's lock; the last group ends the batch, and the seal stays. */
    private fun settleHeld(
        run: ResultRow,
        batchId: UUID,
        group: JsonObject,
        mine: List<ResultRow>,
        attribution: JsonObject,
    ) {
        val now = clock.instant().utc()
        val evidence =
            kotlinx.serialization.json.buildJsonObject {
                put("decision", JsonPrimitive("reject"))
                put("at", JsonPrimitive(now.toInstant().toString()))
                attribution.forEach { (name, value) -> put(name, value) }
            }
        for (r in mine) {
            BatchRows.update({ (BatchRows.batch eq batchId) and (BatchRows.seq eq r[BatchRows.seq]) }) {
                if (neverSent(r)) {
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
            run[Runs.id],
            ProtocolSection.WRITES,
            kotlinx.serialization.json.buildJsonObject {
                put("event", JsonPrimitive("held-reject"))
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
        if (!last) return
        Batches.update({ Batches.id eq batchId }) {
            it[state] = "committed"
            it[committedBy] = (attribution["by"] as? JsonPrimitive)?.content
            it[committedAt] = now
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

    private fun answerEntry(runId: UUID): JsonObject? =
        RunProtocol
            .select(RunProtocol.payload)
            .where { (RunProtocol.run eq runId) and (RunProtocol.section eq ProtocolSection.WRITES.wire) }
            .map { it[RunProtocol.payload] as? JsonObject }
            .firstOrNull { it?.get("answer") == JsonPrimitive(true) }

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

    private val unreachable = AtomicBoolean()

    /** The readiness probe's question: does the ledger's database answer? Only a change of the answer is logged. */
    fun ping(): Boolean {
        val answer =
            runCatching {
                transaction {
                    maxAttempts = 1
                    exec("SELECT 1") { it.next() } == true
                }
            }
        val failure = answer.exceptionOrNull()
        // The report must not become the answer, whatever happens to it.
        runCatching {
            if (failure == null) {
                if (unreachable.getAndSet(false)) log.info("the ledger's database answers again")
            } else if (!unreachable.getAndSet(true)) {
                log.warn(
                    "the ledger's database does not answer: {} sqlstate={}",
                    failure.javaClass.name,
                    failure.sqlState() ?: "(none)",
                )
            }
        }
        return answer.getOrDefault(false)
    }

    /** The D-72 health count: runs the clock abandoned. */
    fun countAbandoned(): Long =
        transaction {
            Runs.selectAll().where { Runs.status eq RunStatus.ABANDONED.wire }.count()
        }

    /**
     * D-46's clock sweep, including runs without an idempotency key. Only OPEN/RUNNING/EVALUATED can expire;
     * WAITING has a sweep of its own ([failWaitingRuns]). The strict boundary and [runBudget] (an `on_event` run by its sync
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
                          -- These end by their own deadline, in the workflow engine.
                          AND kind NOT IN $ENGINE_RUN_KINDS_SQL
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

    /**
     * Ends every run that waits for a decision on a held group: nothing can decide one any more. Such a run was left by
     * an older version, so it has no deadline here; the first sweep takes it. Its undecided rows are recorded like an
     * operator's rejection and the run becomes `failed`. Nothing is sent. A row that a
     * commit had already sent keeps its outcome.
     *
     * One transaction for each run, under the run's lock. Concurrent pods skip each other's locked rows. A run that cannot
     * be ended stays as it is until the next pass and does not keep this one from the others.
     */
    fun failWaitingRuns(): List<UUID> {
        outermost("failWaitingRuns")
        val ended = mutableListOf<UUID>()
        val passedOver = mutableSetOf<UUID>()
        while (true) {
            var taken: UUID? = null
            try {
                ended += failWaitingRun(passedOver) { taken = it } ?: return ended
            } catch (e: Exception) {
                passedOver += taken ?: throw e
                log.error(
                    "waiting run {} could not be failed; the next pass tries again{}",
                    taken,
                    e.databaseError(),
                    e,
                )
            }
        }
    }

    private fun failWaitingRun(
        except: Set<UUID>,
        taken: (UUID) -> Unit,
    ): UUID? {
        val failed =
            transaction(transactionIsolation = Connection.TRANSACTION_READ_COMMITTED) {
                val run =
                    Runs
                        .selectAll()
                        .where {
                            (Runs.status eq RunStatus.WAITING.wire) and (Runs.kind notInList ENGINE_RUN_KINDS) and
                                (Runs.id notInList except)
                        }.orderBy(Runs.startedAt to SortOrder.ASC, Runs.id to SortOrder.ASC)
                        .limit(1)
                        .forUpdate(ForUpdateOption.PostgreSQL.ForUpdate(ForUpdateOption.PostgreSQL.MODE.SKIP_LOCKED))
                        .firstOrNull() ?: return@transaction null
                val id = run[Runs.id]
                taken(id)
                val groups = run[Runs.batchId]?.let(::undecidedGroups).orEmpty()
                val attribution =
                    kotlinx.serialization.json.buildJsonObject {
                        put("by", JsonPrimitive("automation"))
                        put("reason", JsonPrimitive(HELD_UNDECIDED))
                    }
                for (group in groups) {
                    val batch = checkNotNull(run[Runs.batchId])
                    settleHeld(run, batch, group, groupRows(batch, group), attribution)
                }
                val terminal =
                    Runs
                        .updateReturning(terminalColumns, { Runs.id eq id }) {
                            it[status] = RunStatus.FAILED.wire
                            it[endedAt] = clock.instant().utc()
                            it[error] = JsonObject(mapOf("code" to JsonPrimitive(HELD_UNDECIDED)))
                        }.single()
                        .toTerminalRun()
                Triple(id, terminal, groups.size)
            } ?: return null
        val (id, terminal, groups) = failed
        log.info(
            "waiting run failed: run={} recipe={} groups={} started={}",
            id,
            terminal.recipeLabel,
            groups,
            terminal.startedAt,
        )
        observeTerminal(terminal)
        return id
    }

    private fun undecidedGroups(batch: UUID): List<JsonObject> =
        BatchRows
            .selectAll()
            .where { BatchRows.batch eq batch }
            .orderBy(BatchRows.seq to SortOrder.ASC)
            .filter(::undecidedHeld)
            .mapNotNull { it[BatchRows.groupKey] as? JsonObject }
            .distinct()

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
     * The entry is a snapshot at the abandonment. The batch stays `preview`, and an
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
            val entry = finalWrites(batch, all, held)
            insertProtocol(runId, ProtocolSection.WRITES, entry, now)
            insertClosure(runId, batch, now)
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
                    .select(Runs.id, Runs.status, Runs.kind, Runs.routeHistory, Runs.endedAt)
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
            when (RunStatus.of(this[Runs.status])) {
                RunStatus.WAITING, RunStatus.CLOSED -> true
                // A waiting run that [failWaitingRuns] ended was sealed by its close; any other failed run is not.
                RunStatus.FAILED -> isSealed(this[Runs.id])
                else -> false
            }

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

    /** Whether the GET may no longer hand the protocol out; read before it is loaded. The route has asked the role. */
    internal fun isProtocolGetExpired(runId: UUID): Boolean {
        outermost("isProtocolGetExpired")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val row =
                Runs
                    .select(Runs.status, Runs.endedAt)
                    .where { Runs.id eq runId }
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
        return protocol((Runs.id eq runId) and (Runs.callerSubject eq subject), runId)
    }

    /** The protocol of any run, whoever started it. It asks nobody's right: the caller of this function has. */
    fun readProtocol(runId: UUID): ProtocolDocument = protocol(Runs.id eq runId, runId)

    /** The run's kind says which sections there are. */
    private fun protocol(
        readable: Op<Boolean>,
        runId: UUID,
    ): ProtocolDocument {
        outermost("readProtocol")
        return transaction(transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ) {
            val run =
                Runs
                    .select(Runs.kind)
                    .where { readable }
                    .firstOrNull() ?: throw NoSuchRun(runId)
            val workflow = run[Runs.kind] in ENGINE_RUN_KINDS
            val sections =
                if (workflow) WorkflowSection.entries.map { it.wire } else ProtocolSection.entries.map { it.wire }
            val rows =
                RunProtocol
                    .selectAll()
                    .where { RunProtocol.run eq runId }
                    .orderBy(RunProtocol.seq to SortOrder.ASC)
                    .toList()
            ProtocolDocument(
                runId.toString(),
                sections.associateWith { section ->
                    rows.filter { it[RunProtocol.section] == section }.map { row ->
                        val seq = row[RunProtocol.seq]
                        val payload = row[RunProtocol.payload]
                        val opening = section == ProtocolSection.AUTOMATION.wire && seq == 1
                        ProtocolEntry(
                            seq,
                            row[RunProtocol.at].toInstant().toString(),
                            if (opening) restoreOpeningParameters(payload) else payload,
                        )
                    }
                },
                if (workflow) ProtocolDocument.WORKFLOW else ProtocolDocument.RECIPE,
            )
        }
    }

    // jsonb coerces JSON numbers to PostgreSQL numeric. A recipe run's parameter object was stored as JSON text to
    // preserve the full range of its bindings; an authorized protocol read restores the typed object.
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
        }
        open.openingProtocol?.let { payload ->
            RunProtocol.insert {
                it[run] = runId
                it[section] = ProtocolSection.AUTOMATION.wire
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

        /** The `runs.error` code of a waiting run that [failWaitingRuns] ended. */
        private const val HELD_UNDECIDED = "held-undecided"

        /** The totals of a final `writes` entry that the log line of an abandoned run repeats. */
        private val LOGGED_WRITES = listOf("rows", "applied", "failed", "skipped", "unknown", "unsent", "held")
    }
}
