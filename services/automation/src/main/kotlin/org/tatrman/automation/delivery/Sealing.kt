// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.EndOfMemory
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.Cause
import org.tatrman.automation.journal.LockedRun
import org.tatrman.automation.journal.OUTCOME_FAILED
import org.tatrman.automation.journal.OUTCOME_OK
import org.tatrman.automation.journal.endOpenWrites
import org.tatrman.automation.journal.ending
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.lockRun
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.journal.storable
import org.tatrman.automation.ledger.PIECE_RUN_KINDS
import org.tatrman.automation.ledger.PIECE_RUN_KINDS_SQL
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.automation.workflow.Loops
import org.tatrman.automation.workflow.RoundPath
import org.tatrman.automation.workflow.SingleRecipe
import org.tatrman.automation.workflow.ValueException
import org.tatrman.automation.workflow.Verdicts
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/** Why a run failed: `failure` of `result/v1`. */
data class Failure(
    val step: String?,
    val kind: String,
    val message: String,
)

/**
 * Writes a run's one result. Both ends of a workflow call it; the first call wins, a later one changes nothing. It is a
 * transaction of its own on the service's pool, so an end that the engine rolls back and enters again finds the run
 * sealed. Only a run that ends while it is [starting] is sealed on that transaction's connection: nobody else can see its
 * row yet, and when the start is rolled back there is no run.
 */
class Sealing(
    private val db: DataSource,
    private val starting: () -> Connection? = { null },
    /** How long a decision that is drawn for a person is shown to them. */
    private val reviewKept: Duration = Duration.ofDays(400),
) {
    private fun <T> onRun(block: (Connection) -> T): T {
        val own = starting()
        return if (own == null) db.readCommitted(block) else block(own)
    }

    fun sealed(run: UUID): Boolean =
        db.readCommitted { c ->
            c.query("SELECT sealed_at IS NOT NULL FROM automation.runs WHERE id = ?", run) { it.getBoolean(1) }.single()
        }

    /** What is left of the run's time, in whole seconds and never negative. */
    fun rest(run: UUID): Duration =
        onRun { c ->
            c
                .query(
                    "SELECT greatest(0, ceil(extract(epoch FROM deadline - clock_timestamp())))::bigint " +
                        "FROM automation.runs WHERE id = ?",
                    run,
                ) { Duration.ofSeconds(it.getLong(1)) }
                .single()
        }

    /**
     * [kind] and [step] are what the workflow's failed end names, and [message] what the text says there; a null [kind]
     * is the normal end, where [returned] gives the values of its `return` and [step] is the `return` itself. Values that
     * cannot be returned fail the run; that end does not throw, or the engine would come back to it until the deadline.
     */
    fun seal(
        run: UUID,
        kind: String?,
        step: String?,
        message: String? = null,
        returned: ((Connection) -> JsonObject)? = null,
    ) {
        onRun { c ->
            // Before the run is locked, for a value may be one of a staged set, and a cancel must not wait for a store. What
            // a run returns does not change any more. That it could not be read counts only when it is asked for, but after an
            // error of the database nothing more can be done on this connection, and the next error would hide it.
            val read =
                returned?.let {
                    runCatching { it(c) }.onFailure { e ->
                        EndOfMemory.tell(e)
                        if (e is SQLException) throw e
                    }
                }
            val state = lockRun(c, run)
            if (state.sealed) return@onRun
            val cause = state.ending ?: Cause.DEADLINE
            endOpenWrites(c, run, cause, if (state.late || kind == Cause.DEADLINE.kind) "deadline" else "no_answer")
            val rows = steps(c, run)
            var failure = failure(rows, kind, step, state, message)
            var values: JsonObject? = null
            if (failure == null && read != null) {
                try {
                    values = read.getOrThrow()
                } catch (e: ValueException) {
                    failure = Failure(step, STEP, storable(FailureTexts.read(e.message.orEmpty(), e.code)))
                }
            }
            val result = result(c, run, rows, failure, values)
            c.exec(
                "UPDATE automation.runs SET status = ?, partial = r.body ->> 'status' = '$PARTIAL', result = r.body, " +
                    "sealed_at = (r.body ->> 'sealedAt')::timestamptz, " +
                    "ended_at = (r.body ->> 'sealedAt')::timestamptz " +
                    "FROM (SELECT ?::jsonb AS body) r WHERE id = ?",
                if (failure == null) "closed" else "failed",
                result.toString(),
                run,
            )
            protocol(c, run, "result", result)
            Outbox.add(c, run)
            ReviewDraw.draw(c, run, reviewKept)
        }
    }

    private data class StepRow(
        val path: String,
        val outcome: String?,
        val heldBy: String?,
        val error: String?,
        /** The step's own kind of failure; null for the plain one. */
        val kind: String?,
        val code: FailureCode,
        /** Of a step that runs a workflow: the path of what failed in that one. */
        val failedAt: String?,
        val state: String,
        /** A row that is not a step's: the one of a [round][Loops.ROUND] of a loop. */
        val round: Boolean,
        /** What a round's row says of the row that the loop has for it. */
        val item: JsonObject?,
    ) {
        /** The rounds that it stands in. */
        val around = RoundPath.around(path)
    }

    /** The rounds that have an end. What failed in one of them has failed that one, and not the run. */
    private fun ended(rows: List<StepRow>): Set<String> =
        rows.filter { it.round && it.state != "started" }.map { it.path }.toSet()

    /**
     * The reason the workflow names is refined from the ledger. A cancel wins over everything. A step that was held ends the
     * run by what held it, and a run past its deadline is never done. No text from outside is in it ([FailureTexts]).
     * A failure inside a called workflow is named by where it was and as it was there, a `fail` of a text among them. That
     * one ends the run whichever end comes here, for nothing goes on after it; one in a round ends only the round.
     */
    private fun failure(
        rows: List<StepRow>,
        end: String?,
        at: String?,
        run: LockedRun,
        message: String?,
    ): Failure? {
        val over = ended(rows)
        val steps = rows.filter { !it.round && it.around.none(over::contains) }
        val ended = steps.firstOrNull { it.failedAt != null && it.kind == FAIL && it.around.isEmpty() }
        val named = ended ?: steps.firstOrNull { it.path == at }
        val step = named?.failedAt?.takeIf { ended != null || end == STEP } ?: at
        val kind = if (ended != null) FAIL else end
        // An end of the called workflow has no row, and the step that runs it has its words.
        val row = steps.firstOrNull { it.path == step } ?: named
        val cause =
            when {
                run.cancelled -> Cause.CANCEL
                kind == null -> Cause.DEADLINE.takeIf { run.late }
                kind == STEP && row != null ->
                    Cause.entries.firstOrNull { it.heldBy == row.heldBy } ?: Cause.DEADLINE.takeIf { run.late }
                kind == STEP || kind == Cause.DEADLINE.kind -> Cause.DEADLINE
                else -> null
            }
        val held = steps.firstOrNull { it.heldBy == cause?.heldBy }?.path
        return when (cause) {
            Cause.CANCEL -> Failure(held, cause.kind, "the run was cancelled")
            Cause.DEADLINE -> {
                val broken = steps.lastOrNull { it.error != null && it.outcome != OUTCOME_OK && it.failedAt == null }
                val code =
                    broken
                        ?.code
                        ?.takeIf { it != FailureCode.OWN }
                        ?.let { ": ${it.value}" }
                        .orEmpty()
                val failing = broken?.let { "; step ${it.path} kept failing$code" }.orEmpty()
                Failure(broken?.path ?: held, cause.kind, "the run's deadline passed$failing")
            }
            Cause.PAUSE -> Failure(step, cause.kind, "the service was paused when the run reached a write")
            null -> {
                val error = row?.error?.let { FailureTexts.read(it, row.code) }
                // A step may say what kind of failure its own is.
                val own = row?.kind.takeIf { kind == STEP }
                kind?.let { Failure(step, own ?: it, error ?: message ?: "step $step failed") }
            }
        }
    }

    private fun steps(
        c: Connection,
        run: UUID,
    ): List<StepRow> =
        c.query(
            "SELECT step_path, outcome, held_by, error, failure_kind, failure_code, " +
                "effect_detail ->> '${CalledRows.FAILED_AT}', state, kind = '${Loops.ROUND}', " +
                "CASE WHEN kind = '${Loops.ROUND}' THEN (output -> 'item')::text END FROM automation.effects " +
                "WHERE run_id = ? ORDER BY started_at, step_path",
            run,
        ) {
            StepRow(
                it.getString(1),
                it.getString(2),
                it.getString(3),
                it.getString(4),
                it.getString(5),
                FailureCode.stored(it.getString(6)),
                it.getString(7),
                it.getString(8),
                it.getBoolean(9),
                it.getString(10)?.let { item -> Json.parseToJsonElement(item).jsonObject },
            )
        }

    /**
     * The rounds of the run's loops, in the order they began. One that the run's end met open has failed, by what was held
     * in it. A round that came to its end is `partial` when something in it was refused, or a round inside it failed.
     */
    private fun rounds(
        rows: List<StepRow>,
        refused: List<JsonObject>,
    ): List<JsonObject> {
        val rounds = rows.filter { it.round }

        fun failed(round: StepRow) = round.state == "started" || round.outcome == OUTCOME_FAILED
        val lessThanWhole =
            (rounds.filter(::failed).map { it.path } + refused.map { (it.getValue("step") as JsonPrimitive).content })
                .flatMap(RoundPath::around)
                .toSet()
        val held = rows.filter { it.heldBy != null }.flatMap { row -> row.around.map { it to row.path } }.toMap()
        return rounds.map { round ->
            val at = checkNotNull(RoundPath.of(round.path)) { "${round.path} is no path of a round" }
            buildJsonObject {
                put("step", at.loop)
                put("round", at.number)
                put("item", round.item ?: JsonObject(emptyMap()))
                put(
                    "outcome",
                    when {
                        failed(round) -> FAILED
                        round.path in lessThanWhole -> PARTIAL
                        else -> DONE
                    },
                )
                (round.failedAt ?: held[round.path].takeIf { round.state == "started" })?.let { put("failedAt", it) }
            }
        }
    }

    /** One [part] of what the run's decisions came to, each entry with its step. */
    private fun verdicts(
        c: Connection,
        run: UUID,
        part: String,
    ): List<JsonObject> =
        c
            .query(
                "SELECT step_path, (verdicts -> ?)::text FROM automation.effects " +
                    "WHERE run_id = ? AND verdicts IS NOT NULL ORDER BY started_at, step_path",
                part,
                run,
            ) { row ->
                val step = JsonPrimitive(row.getString(1))
                Json.parseToJsonElement(row.getString(2)).jsonArray.map {
                    JsonObject(
                        mapOf("step" to step) + it.jsonObject,
                    )
                }
            }.flatten()

    /** `result/v1`. */
    private fun result(
        c: Connection,
        run: UUID,
        rows: List<StepRow>,
        failure: Failure?,
        /** Null for a run that ended without a `return`: at a write that waits for a person. */
        returned: JsonObject?,
    ): JsonObject {
        val effects =
            c.query(
                "SELECT step_path, operation, effect, effect_detail::text, " +
                    // The author of a workflow says with its `return` what a caller sees; a direct call has no author.
                    "CASE WHEN (SELECT kind FROM automation.runs WHERE id = run_id) NOT IN $PIECE_RUN_KINDS_SQL " +
                    "THEN output::text END FROM automation.effects " +
                    "WHERE run_id = ? AND write AND effect IS NOT NULL ORDER BY started_at, step_path",
                run,
            ) { row ->
                buildJsonObject {
                    put("step", row.getString(1))
                    row.getString(2)?.let { put("operation", it) }
                    put("effect", row.getString(3))
                    row.getString(4)?.let { detail ->
                        Json.parseToJsonElement(detail).jsonObject.forEach { (name, value) -> put(name, value) }
                    }
                    row
                        .getString(5)
                        ?.let { Json.parseToJsonElement(it).jsonObject }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { put("outputs", it) }
                }
            }
        val refused = verdicts(c, run, Verdicts.REFUSED)
        val rounds = rounds(rows, refused)
        val status =
            when {
                failure != null -> FAILED
                refused.isNotEmpty() || rounds.any { it["outcome"] != JsonPrimitive(DONE) } -> PARTIAL
                else -> DONE
            }
        return c
            .query(
                "SELECT request_id, workflow, key::text, dry_run, started_at, clock_timestamp(), recipe, kind, " +
                    "slot, bundle_id " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) { row ->
                val (subject, name) =
                    when {
                        row.getString(8) !in PIECE_RUN_KINDS -> row.getString(8) to row.getString(7)
                        row.getString(2) == SingleRecipe.WORKFLOW -> "recipe" to row.getString(7)
                        else -> "workflow" to row.getString(2)
                    }
                buildJsonObject {
                    put("schema", "result/v1")
                    put("runId", run.toString())
                    put("requestId", row.getString(1))
                    put(subject, name)
                    put("key", Json.parseToJsonElement(row.getString(3)))
                    put("status", status)
                    put("dryRun", row.getBoolean(4))
                    // Which commit of the preview was tried; a run of what is served has neither.
                    row.getString(9)?.let {
                        put("slot", it)
                        put("bundleId", row.getString(10))
                    }
                    put("startedAt", instant(row.getObject(5, OffsetDateTime::class.java)))
                    put("sealedAt", instant(row.getObject(6, OffsetDateTime::class.java)))
                    // Nothing else has a `return`.
                    if (failure == null && subject == "workflow") returned?.let { put("returned", it) }
                    put("decisions", JsonArray(verdicts(c, run, Verdicts.DECISIONS)))
                    put("refused", JsonArray(refused))
                    put("effects", JsonArray(effects))
                    put("rounds", JsonArray(rounds))
                    put("failure", failure?.let(::json) ?: JsonNull)
                    put("protocol", "/automation/runs/$run/protocol")
                }
            }.single()
    }

    private fun json(failure: Failure): JsonObject =
        buildJsonObject {
            put("step", failure.step)
            put("kind", failure.kind)
            put("message", failure.message)
        }

    private fun instant(at: OffsetDateTime): String = at.toInstant().toString()

    internal companion object {
        private const val STEP = "step"

        /** The kind of a failure that the text itself says. */
        const val FAIL = "fail"

        /** The status of a run, and the outcomes of a round. */
        private const val DONE = "done"
        private const val FAILED = "failed"

        /** It reached its end, with candidates that got no route or with rounds that failed. */
        private const val PARTIAL = "partial"
    }
}
