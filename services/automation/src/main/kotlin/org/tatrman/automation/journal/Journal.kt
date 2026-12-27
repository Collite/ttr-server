// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.automation.workflow.Leave
import org.tatrman.automation.workflow.SoFar
import org.tatrman.automation.workflow.Step
import org.tatrman.automation.workflow.StepAnswer
import org.tatrman.automation.workflow.Verdicts
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** What a step answers the engine: the value of `ttr_<step>_outcome`. */
const val OUTCOME_OK = "ok"
const val OUTCOME_FAILED = "failed"

/** What the journal decides when a step is entered. */
sealed interface Entry {
    /** Perform the step; "started" is committed. */
    data class Perform(
        val attempt: Int,
    ) : Entry

    /** Perform nothing: the step has its answer. */
    data class Answered(
        val outcome: String,
        val output: JsonObject? = null,
    ) : Entry
}

/** The run's row, locked: whether it is sealed, and whether its deadline has passed by the database's clock. */
internal data class LockedRun(
    val sealed: Boolean,
    val late: Boolean,
    val dry: Boolean,
    /** What is left until the deadline; null for a run without one. */
    val rest: Duration?,
)

internal fun lockRun(
    c: Connection,
    run: UUID,
): LockedRun =
    c
        .query(
            "SELECT sealed_at IS NOT NULL, clock_timestamp() > deadline, dry_run, " +
                "floor(extract(epoch FROM deadline - clock_timestamp()) * 1000)::text FROM automation.runs " +
                "WHERE id = ? FOR UPDATE",
            run,
        ) {
            val rest = it.getString(4)?.let { left -> Duration.ofMillis(left.toLong()) }
            LockedRun(it.getBoolean(1), it.getBoolean(2), it.getBoolean(3), rest)
        }.single()

/** One entry of a workflow run's protocol; the caller holds the run's row. */
internal fun protocol(
    c: Connection,
    run: UUID,
    section: String,
    payload: JsonObject,
) {
    c.exec(
        "INSERT INTO automation.run_protocol (run, section, seq, payload) VALUES (?, ?, " +
            "(SELECT coalesce(max(seq), 0) + 1 FROM automation.run_protocol WHERE run = ? AND section = ?), ?::jsonb)",
        run,
        section,
        run,
        section,
        payload.toString(),
    )
}

/**
 * The journal of effects: the only place that says whether a step may be performed. The engine may enter a step any
 * number of times (a killed process, a lost connection); the journal makes every further entry harmless. Each call is a
 * transaction of its own on the service's pool, never on the engine's connection.
 */
class Journal(
    private val db: DataSource,
    private val replica: String,
) {
    private val log = LoggerFactory.getLogger(Journal::class.java)

    fun enter(
        run: UUID,
        path: String,
        step: Step,
        instance: String,
    ): Entry =
        db.readCommitted { c ->
            val state = lockRun(c, run)
            val row = row(c, run, path)
            when {
                state.sealed -> Entry.Answered(OUTCOME_FAILED)
                row != null && row.state != "started" -> Entry.Answered(row.outcome ?: OUTCOME_FAILED, row.output)
                state.late -> notPerformed(c, run, path, step, instance, row)
                state.dry && step.write -> skipped(c, run, path, step, instance)
                row == null -> {
                    insert(c, run, path, step, instance, "started")
                    Entry.Perform(step.firstAttempt)
                }
                // Of a step that counts its sends, a row without one says that nothing has left yet.
                step.retryable || row.attempt == 0 -> {
                    val more = if (step.counted) 0 else 1
                    c.exec(
                        "UPDATE automation.effects SET attempt = attempt + ?, replica = ? WHERE run_id = ? AND step_path = ?",
                        more,
                        replica,
                        run,
                        path,
                    )
                    Entry.Perform(row.attempt + more)
                }
                else -> {
                    notConfirmed(c, run, path, why(row.whyUnconfirmed), OUTCOME_OK)
                    stepEntry(c, run, path, step, row.attempt, OUTCOME_OK)
                    Entry.Answered(OUTCOME_OK)
                }
            }
        }

    /**
     * Counts a send of a step before it leaves, and keeps the [key] it leaves with. Nothing leaves for a run that is sealed
     * or past its deadline, or when [limit] sends have left already. [so] is what the entry that asks knows of its own sends:
     * by it a write whose deadline has passed is one that may have run, or one that never left.
     */
    fun leave(
        run: UUID,
        path: String,
        step: Step,
        key: String?,
        limit: Int?,
        so: SoFar,
    ): Leave =
        db.readCommitted { c ->
            val state = lockRun(c, run)
            val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
            when {
                state.sealed -> Leave.Over(OUTCOME_FAILED)
                row.state != "started" -> Leave.Over(row.outcome ?: OUTCOME_FAILED)
                // Another entry has sent after this one, and is the one to say what became of the write.
                state.late && so.last in 1..<row.attempt -> Leave.NoneLeft(row.attempt, row.whyUnconfirmed)
                state.late -> {
                    val others = why(row.whyUnconfirmed).takeIf { row.attempt > so.last }
                    notPerformed(c, run, path, step, "", row, so.unknown ?: others, so.met)
                    Leave.Over(OUTCOME_FAILED)
                }
                limit != null && row.attempt >= limit -> Leave.NoneLeft(row.attempt, row.whyUnconfirmed)
                else -> {
                    c.exec(
                        "UPDATE automation.effects SET attempt = attempt + 1, idempotency_key = ? " +
                            "WHERE run_id = ? AND step_path = ?",
                        key,
                        run,
                        path,
                    )
                    Leave.Go(row.attempt + 1, row.whyUnconfirmed, state.rest)
                }
            }
        }

    /** How a row ends by its step's answer. */
    private class End(
        val state: String,
        val outcome: String,
        val effect: String? = null,
        val detail: JsonObject? = null,
        val output: JsonObject? = null,
        val error: String? = null,
        val kind: String? = null,
        val verdicts: Verdicts? = null,
    )

    private fun end(
        step: Step,
        answer: StepAnswer,
    ): End =
        when (answer) {
            is StepAnswer.Done ->
                End(
                    "finished",
                    OUTCOME_OK,
                    if (step.write) CONFIRMED else null,
                    output = answer.output,
                    verdicts = answer.verdicts,
                )
            is StepAnswer.Failed ->
                if (step.write) {
                    End("not_confirmed", OUTCOME_FAILED, NOT_CONFIRMED, why("target_error"), error = answer.message)
                } else {
                    End(
                        "failed",
                        OUTCOME_FAILED,
                        error = answer.message,
                        kind = answer.kind,
                        verdicts = answer.verdicts,
                    )
                }
            is StepAnswer.Wrote ->
                End(
                    if (answer.effect == NOT_CONFIRMED) "not_confirmed" else "finished",
                    if (answer.failure == null) OUTCOME_OK else OUTCOME_FAILED,
                    answer.effect,
                    answer.detail,
                    answer.output,
                    answer.failure,
                )
            is StepAnswer.NotSent -> End("not_sent", OUTCOME_FAILED, error = answer.message)
            is StepAnswer.Settled -> error("the ledger has given this step its end")
        }

    /**
     * The step's answer, and its outcome for the engine. A row is finished at most once, and a sealed run changes no more.
     * When another entry has finished the row, the engine goes on by that end, and what a write answered here is kept beside
     * it. Null when another entry has sent the write after this one, which can speak only of its own sends: the row stays
     * as it is, and the step is the other entry's to end.
     */
    fun finish(
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        answer: StepAnswer,
    ): String? {
        if (answer is StepAnswer.Settled) return answer.outcome
        val own = (answer as? StepAnswer.Wrote)?.own ?: (answer as? StepAnswer.NotSent)?.own
        val end = end(step, answer)
        return db.readCommitted { c ->
            if (lockRun(c, run).sealed) {
                log.info("run {}: the answer of step {} came after the run was sealed", run, path)
                if (step.write) {
                    aside(
                        c,
                        run,
                        path,
                        step,
                        own ?: count(c, run, path, step, attempt),
                        end,
                        answer.evaluation,
                        sealed = true,
                    )
                }
                return@readCommitted end.outcome
            }
            if (step.write && own != null) {
                val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
                if (row.state == "started" && row.attempt > own) {
                    aside(c, run, path, step, own, end, answer.evaluation, sealed = false)
                    return@readCommitted null
                }
            }
            val finished =
                c.exec(
                    "UPDATE automation.effects SET state = ?, outcome = ?, effect = ?, effect_detail = ?::jsonb, " +
                        "output = ?::jsonb, error = ?, failure_kind = ?, verdicts = ?::jsonb, " +
                        "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ? AND state = 'started'",
                    end.state,
                    end.outcome,
                    end.effect,
                    end.detail?.toString(),
                    end.output?.toString(),
                    end.error?.let(::storable),
                    end.kind,
                    end.verdicts?.summary()?.toString(),
                    run,
                    path,
                )
            if (finished == 1) {
                end.verdicts?.let { VerdictRows.replace(c, run, path, it) }
                stepEntry(c, run, path, step, count(c, run, path, step, attempt), end.outcome, answer.evaluation)
                return@readCommitted end.outcome
            }
            log.info("run {}: the answer of step {} came after the step had its end", run, path)
            if (step.write) {
                aside(
                    c,
                    run,
                    path,
                    step,
                    own ?: count(c, run, path, step, attempt),
                    end,
                    answer.evaluation,
                    sealed = false,
                )
            }
            row(c, run, path)?.outcome ?: end.outcome
        }
    }

    /** The sends of the step so far; [attempt] for a step that does not count them itself. */
    private fun count(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
    ): Int = if (step.counted) checkNotNull(row(c, run, path)).attempt else attempt

    /** The row stays as it is, and so does a result; whoever looks into the write finds here what became of it. */
    private fun aside(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        end: End,
        evaluation: JsonObject?,
        sealed: Boolean,
    ) = protocol(
        c,
        run,
        if (sealed) "addendum" else "step",
        buildJsonObject {
            put("what", if (sealed) "late_answer" else "other_entry")
            put("step", path)
            put("attempt", attempt)
            step.operation?.let { put("operation", it) }
            put("state", end.state)
            end.effect?.let { put("effect", it) }
            end.detail?.let { put("detail", it) }
            end.output?.let { put("output", it) }
            end.error?.let { put("error", storable(it)) }
            evaluation?.forEach { (name, value) -> put(name, value) }
        },
    )

    /** An exception on its way to the engine, which enters the step again when the job's lock has lapsed. */
    fun broke(
        run: UUID,
        path: String,
        cause: Throwable,
    ) {
        db.readCommitted { c ->
            c.exec(
                "UPDATE automation.effects SET error = ? WHERE run_id = ? AND step_path = ? AND state = 'started'",
                storable(cause.message ?: cause.javaClass.simpleName),
                run,
                path,
            )
        }
    }

    /** A dry run sends no write: its step succeeds, and the steps after it say that it was skipped. */
    private fun skipped(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
    ): Entry {
        insert(c, run, path, step, instance, "skipped")
        c.exec(
            "UPDATE automation.effects SET attempt = 0, outcome = '$OUTCOME_OK', effect = '$SKIPPED', " +
                "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ?",
            run,
            path,
        )
        stepEntry(c, run, path, step, 0, OUTCOME_OK)
        return Entry.Answered(OUTCOME_OK)
    }

    /**
     * The deadline has passed: nothing starts, and nothing already started is sent again. [unknown] says why a write that
     * may have run is not confirmed; it is null when no send of it has left.
     */
    private fun notPerformed(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        row: Row?,
        unknown: JsonObject? = row?.let { why(it.whyUnconfirmed) },
        met: JsonObject? = null,
    ): Entry {
        when {
            row == null -> insert(c, run, path, step, instance, "held")
            row.attempt == 0 || step.write && unknown == null ->
                c.exec("UPDATE automation.effects SET state = 'held' WHERE run_id = ? AND step_path = ?", run, path)
            step.write -> notConfirmed(c, run, path, checkNotNull(unknown), OUTCOME_FAILED)
            else ->
                c.exec(
                    "UPDATE automation.effects SET state = 'failed' WHERE run_id = ? AND step_path = ?",
                    run,
                    path,
                )
        }
        c.exec(
            "UPDATE automation.effects SET held_by = 'deadline', outcome = '$OUTCOME_FAILED', " +
                "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ?",
            run,
            path,
        )
        stepEntry(c, run, path, step, row?.attempt ?: step.firstAttempt, OUTCOME_FAILED, met)
        return Entry.Answered(OUTCOME_FAILED)
    }

    private fun insert(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        state: String,
    ) {
        c.exec(
            "INSERT INTO automation.effects (run_id, step_path, kind, operation, write, retryable, state, attempt, " +
                "engine_instance, replica) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            run,
            path,
            step.kind,
            step.operation,
            step.write,
            step.retryable,
            state,
            step.firstAttempt,
            instance,
            replica,
        )
    }

    /** A write that may have run, and [why] nobody can say. */
    private fun notConfirmed(
        c: Connection,
        run: UUID,
        path: String,
        why: JsonObject,
        outcome: String,
    ) {
        c.exec(
            "UPDATE automation.effects SET state = 'not_confirmed', effect = '$NOT_CONFIRMED', " +
                "effect_detail = ?::jsonb, outcome = ?, finished_at = clock_timestamp() " +
                "WHERE run_id = ? AND step_path = ?",
            why.toString(),
            outcome,
            run,
            path,
        )
    }

    private fun stepEntry(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        outcome: String,
        evaluation: JsonObject? = null,
    ) {
        val row = checkNotNull(row(c, run, path))
        protocol(
            c,
            run,
            "step",
            buildJsonObject {
                put("step", path)
                put("attempt", attempt)
                put("kind", step.kind)
                step.operation?.let { put("operation", it) }
                put("state", row.state)
                put("outcome", outcome)
                row.effect?.let { put("effect", it) }
                row.heldBy?.let { put("heldBy", it) }
                row.error?.let { put("error", it) }
                if (afterSkippedWrite(c, run, path)) put("afterSkippedWrite", true)
                evaluation?.forEach { (name, value) -> put(name, value) }
            },
        )
    }

    /** What such a step read may not be what it would have been. */
    private fun afterSkippedWrite(
        c: Connection,
        run: UUID,
        path: String,
    ): Boolean =
        c
            .query(
                "SELECT EXISTS (SELECT 1 FROM automation.effects WHERE run_id = ? AND step_path <> ? AND state = 'skipped')",
                run,
                path,
            ) { it.getBoolean(1) }
            .single()

    private data class Row(
        val state: String,
        val outcome: String?,
        val attempt: Int,
        val effect: String?,
        val heldBy: String?,
        val error: String?,
        val output: JsonObject?,
    ) {
        /** By an exception, else by the end of the process that sent it. */
        val whyUnconfirmed: String get() = if (error == null) "restart" else "no_answer"
    }

    private val Step.firstAttempt: Int get() = if (counted) 0 else 1

    private fun row(
        c: Connection,
        run: UUID,
        path: String,
    ): Row? =
        c
            .query(
                "SELECT state, outcome, attempt, effect, held_by, error, output::text FROM automation.effects " +
                    "WHERE run_id = ? AND step_path = ?",
                run,
                path,
            ) {
                Row(
                    it.getString(1),
                    it.getString(2),
                    it.getInt(3),
                    it.getString(4),
                    it.getString(5),
                    it.getString(6),
                    it.getString(7)?.let { output -> Json.parseToJsonElement(output).jsonObject },
                )
            }.firstOrNull()

    companion object {
        internal const val CONFIRMED = "done_confirmed"
        internal const val NOT_CONFIRMED = "done_not_confirmed"
        internal const val SKIPPED = "skipped"

        internal fun why(reason: String) = JsonObject(mapOf("why" to JsonPrimitive(reason)))
    }
}
