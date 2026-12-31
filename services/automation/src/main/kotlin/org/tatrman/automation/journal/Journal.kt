// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.ledger.RUN_KIND_CHECK
import org.tatrman.automation.workflow.Counting
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.automation.workflow.Leave
import org.tatrman.automation.workflow.SoFar
import org.tatrman.automation.workflow.StagingFailed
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

/** The workflow ends here, without a failure and without a value. */
const val OUTCOME_END = "end"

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

/** The run's row, locked: whether it is sealed or cancelled, and whether its deadline has passed by the database's clock. */
internal data class LockedRun(
    val sealed: Boolean,
    val late: Boolean,
    val dry: Boolean,
    /** Its caller has asked for its end. */
    val cancelled: Boolean,
    /** What is left until the deadline; null for a run without one. */
    val rest: Duration?,
)

internal fun lockRun(
    c: Connection,
    run: UUID,
): LockedRun {
    // The clock is read by a statement of its own: one that waits for the lock may have read it before the wait.
    c.query("SELECT 1 FROM automation.runs WHERE id = ? FOR UPDATE", run) {}
    return c
        .query(
            "SELECT sealed_at IS NOT NULL, clock_timestamp() > deadline, " +
                // A check's writes are performed: what answers them is the golden case.
                "dry_run AND kind <> '$RUN_KIND_CHECK', " +
                "floor(extract(epoch FROM deadline - clock_timestamp()) * 1000)::text, " +
                "cancel_requested_at IS NOT NULL FROM automation.runs WHERE id = ?",
            run,
        ) {
            val rest = it.getString(4)?.let { left -> Duration.ofMillis(left.toLong()) }
            LockedRun(it.getBoolean(1), it.getBoolean(2), it.getBoolean(3), it.getBoolean(5), rest)
        }.single()
}

/**
 * One entry of a workflow run's protocol; the caller holds the run's row. Its time is read here, under that lock: the
 * column's default is when the transaction began, which may have waited for a seal since. Of a run whose protocol was
 * deleted nothing is written any more: it would lie there for ever.
 */
internal fun protocol(
    c: Connection,
    run: UUID,
    section: String,
    payload: JsonObject,
) {
    c.exec(
        "INSERT INTO automation.run_protocol (run, section, seq, payload, at) SELECT id, ?, " +
            "(SELECT coalesce(max(seq), 0) + 1 FROM automation.run_protocol WHERE run = ? AND section = ?), " +
            "?::jsonb, clock_timestamp() FROM automation.runs WHERE id = ? AND protocol_deleted_at IS NULL",
        section,
        run,
        section,
        payload.toString(),
        run,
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
    pause: Pause,
) {
    private val log = LoggerFactory.getLogger(Journal::class.java)
    private val gate = Gate(pause)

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
                row != null && row.state != "started" -> row.answered()
                else -> {
                    // A step that counts its sends asks again before each of them, and knows then whether one is left.
                    val leaves = step.write && !step.awaitsApproval && (row == null || !step.counted && step.retryable)
                    val held = gate.holds(c, state, leaves)
                    held?.let { notPerformed(c, run, path, step, instance, row, it) }
                        ?: begin(c, run, path, step, instance, state, row)
                }
            }
        }

    /**
     * Whether [enter] would perform nothing for a step that only reads: its run has its end or has to end, or the step has
     * one. None of these is ever taken back. Without a lock, for one that only asks.
     */
    fun isOver(
        run: UUID,
        path: String,
    ): Boolean =
        db.readCommitted { c ->
            c
                .query(
                    "SELECT r.sealed_at IS NOT NULL OR r.cancel_requested_at IS NOT NULL " +
                        "OR coalesce(clock_timestamp() > r.deadline, false) " +
                        "OR EXISTS (SELECT 1 FROM automation.effects e " +
                        "WHERE e.run_id = r.id AND e.step_path = ? AND e.state <> 'started') " +
                        "FROM automation.runs r WHERE r.id = ?",
                    path,
                    run,
                ) { it.getBoolean(1) }
                .single()
        }

    /** The answer of a step that has its end. */
    private fun Row.answered() = Entry.Answered(outcome ?: OUTCOME_FAILED, output)

    private fun begin(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        state: LockedRun,
        row: Row?,
    ): Entry =
        when {
            state.dry && step.write && !step.awaitsApproval -> skipped(c, run, path, step, instance)
            row == null -> {
                insert(c, run, path, step, instance, "started")
                Entry.Perform(step.firstAttempt)
            }
            // Of a step that counts its sends, a row says that nothing has left: none is counted, or none of them left.
            step.retryable || row.attempt == 0 || row.notSent != null -> {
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
                stepEntry(c, run, path, row.attempt, OUTCOME_OK)
                Entry.Answered(OUTCOME_OK)
            }
        }

    /**
     * Counts a send of a step before it leaves, and keeps the [key] it leaves with. Nothing leaves for a run that is sealed,
     * for one that the [gate] holds, or when [limit] sends have left already. A write that is held is one that may have run, or
     * one that never left, by what the row says of its sends ([met]).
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
            if (state.sealed) return@readCommitted Leave.Over(OUTCOME_FAILED)
            if (row.state != "started") return@readCommitted Leave.Over(row.outcome ?: OUTCOME_FAILED)
            // A write that would not leave anyway ends without the pause.
            val spent = limit != null && row.attempt >= limit
            val held = gate.holds(c, state, leaves = step.write && !spent)
            val why = row.whyUnconfirmed.takeIf { row.notSent == null }
            when {
                // Another entry has sent after this one, and is the one to say what became of the write.
                held != null && so.last in 1..<row.attempt -> Leave.NoneLeft(row.attempt, why, row.notSent)
                held != null -> {
                    notPerformed(c, run, path, step, "", row, held, so.met)
                    Leave.Over(OUTCOME_FAILED)
                }
                spent -> Leave.NoneLeft(row.attempt, why, row.notSent)
                else -> {
                    c.exec(
                        "UPDATE automation.effects SET attempt = attempt + 1, idempotency_key = ? " +
                            "WHERE run_id = ? AND step_path = ?",
                        key,
                        run,
                        path,
                    )
                    Leave.Go(row.attempt + 1, why, state.rest)
                }
            }
        }

    /** The sends of one entry into a step, which leave with this [key]. */
    inner class EntrySends(
        private val run: UUID,
        private val path: String,
        private val step: Step,
        private val key: String?,
    ) : Counting {
        /** The send that is out, or whose answer the ledger does not have yet. */
        var open: Int? = null
            private set

        /** The number of the entry's last send; null before the first. */
        var last: Int? = null
            private set

        override fun leave(
            limit: Int?,
            so: SoFar,
        ) = leave(run, path, step, key, limit, so).also {
            if (it is Leave.Go) {
                open = it.attempt
                last = it.attempt
            }
        }

        override fun met(
            attempt: Int,
            answer: StepAnswer,
        ) {
            met(run, path, step, attempt, answer)
            open = null
        }
    }

    fun sends(
        run: UUID,
        path: String,
        step: Step,
        key: String?,
    ) = EntrySends(run, path, step, key)

    /** Of a write only: a read has nothing to keep of its sends. */
    private fun keep(
        c: Connection,
        run: UUID,
        path: String,
        sends: KnownSends,
    ) = c.exec(
        "UPDATE automation.effects SET sends = ?::jsonb WHERE run_id = ? AND step_path = ? AND write",
        sends.json().toString(),
        run,
        path,
    )

    /**
     * What send [attempt] of a write met when another may follow. It is written before the entry waits for that one: whoever
     * ends the run meanwhile has only the row to go by. An answer that comes after the end is kept beside it.
     */
    fun met(
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        answer: StepAnswer,
    ) = db.readCommitted { c ->
        val sealed = lockRun(c, run).sealed
        val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
        if (sealed || row.state != "started") {
            aside(c, run, path, step, attempt, end(step, answer), answer.evaluation, sealed)
        } else {
            keep(c, run, path, row.sends.after(attempt, answer))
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
        /** Whose text the [error] is. */
        val code: FailureCode? = null,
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
                    End(
                        "not_confirmed",
                        OUTCOME_FAILED,
                        NOT_CONFIRMED,
                        why("target_error"),
                        error = answer.message,
                        code = answer.code,
                    )
                } else {
                    End(
                        "failed",
                        OUTCOME_FAILED,
                        error = answer.message,
                        code = answer.code,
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
                    answer.failure?.message,
                    answer.failure?.code,
                )
            is StepAnswer.NeedsApproval ->
                End(NEEDS_APPROVAL, OUTCOME_END, NEEDS_APPROVAL, JsonObject(mapOf("values" to answer.values)))
            is StepAnswer.NotSent -> End("not_sent", OUTCOME_FAILED, error = answer.message, code = answer.code)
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
                    if (answer is StepAnswer.NotSent) keep(c, run, path, row.sends.after(own, answer))
                    aside(c, run, path, step, own, end, answer.evaluation, sealed = false)
                    return@readCommitted null
                }
            }
            if (step.kind == WorkflowStep.DECIDE) {
                // The model's verdict table has the rows of the latest entry, so the run's result has its decision too.
                val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
                if (row.state == "started" && row.attempt > attempt) return@readCommitted null
            }
            val finished =
                c.exec(
                    "UPDATE automation.effects SET state = ?, outcome = ?, effect = ?, effect_detail = ?::jsonb, " +
                        "output = ?::jsonb, error = ?, failure_code = ?, failure_kind = ?, verdicts = ?::jsonb, " +
                        "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ? AND state = 'started'",
                    end.state,
                    end.outcome,
                    end.effect,
                    end.detail?.toString(),
                    end.output?.toString(),
                    end.error?.let(::storable),
                    end.code?.value,
                    end.kind,
                    end.verdicts?.summary()?.toString(),
                    run,
                    path,
                )
            if (finished == 1) {
                end.verdicts?.let { VerdictRows.replace(c, run, path, it) }
                stepEntry(c, run, path, count(c, run, path, step, attempt), end.outcome, answer.evaluation)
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

    /**
     * An exception on its way to the engine, which enters the step again when the job's lock has lapsed. [lost] is the send
     * whose answer it took with it; null when none was out, and then it is no loss.
     */
    fun broke(
        run: UUID,
        path: String,
        cause: Throwable,
        lost: Int? = null,
    ) {
        db.readCommitted { c ->
            lockRun(c, run)
            val row = row(c, run, path)
            if (row?.state == "started") keep(c, run, path, row.sends.broke(lost))
            c.exec(
                "UPDATE automation.effects SET error = ?, failure_code = ? " +
                    "WHERE run_id = ? AND step_path = ? AND state = 'started'",
                storable(cause.message ?: cause.javaClass.simpleName),
                if (cause is StagingFailed) FailureTexts.STAGING_FAILED else FailureTexts.STEP_BROKEN,
                run,
                path,
            )
        }
    }

    /**
     * Ends a step whose entry ran out of memory: entered again it would need as much. [lost] as at [broke]; [own] is the
     * number of the entry's last send, or what the row had when it began. A step that has its end already keeps it, and is
     * answered as at [enter]. When the entry had come to its answer ([came]), that end is its own or it is noted already.
     * Null as at [finish].
     */
    fun outOfMemory(
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        own: Int,
        lost: Int?,
        came: Boolean,
    ): Entry.Answered? {
        val answer =
            db.readCommitted { c ->
                val sealed = lockRun(c, run).sealed
                val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
                if (came && !sealed && row.state != "started") return@readCommitted null
                val sends = row.sends.broke(lost)
                if (row.state == "started") keep(c, run, path, sends)
                row.copy(sends = sends).outOfMemory(step.write, own)
            }
        if (answer != null) finish(run, path, step, attempt, answer) ?: return null
        // Another entry can have ended the step in between too: the row says how, and with what.
        return db.readCommitted { c ->
            val sealed = lockRun(c, run).sealed
            val row = checkNotNull(row(c, run, path)) { "the step $path was not entered" }
            if (sealed) Entry.Answered(OUTCOME_FAILED) else row.answered()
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
        stepEntry(c, run, path, 0, OUTCOME_OK)
        return Entry.Answered(OUTCOME_OK)
    }

    /** The gate is closed: nothing starts, and nothing already started is sent again. [met] is for the protocol. */
    private fun notPerformed(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        row: Row?,
        cause: Cause,
        met: JsonObject? = null,
    ): Entry {
        val unknown = row?.let { it.unconfirmed(it.whyUnconfirmed) }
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
            "UPDATE automation.effects SET held_by = ?, outcome = '$OUTCOME_FAILED', " +
                "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ?",
            cause.heldBy,
            run,
            path,
        )
        stepEntry(c, run, path, row?.attempt ?: step.firstAttempt, OUTCOME_FAILED, met ?: row?.sends?.met)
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

    private val Step.firstAttempt: Int get() = if (counted) 0 else 1

    companion object {
        internal const val CONFIRMED = "done_confirmed"
        internal const val NOT_CONFIRMED = "done_not_confirmed"
        internal const val SKIPPED = "skipped"

        /** The state and the effect of a write that waits for a person. */
        internal const val NEEDS_APPROVAL = "needs_approval"

        internal fun why(reason: String) = JsonObject(mapOf("why" to JsonPrimitive(reason)))
    }
}
