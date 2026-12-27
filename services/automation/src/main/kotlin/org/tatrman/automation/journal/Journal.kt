// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import org.tatrman.automation.workflow.Step
import org.tatrman.automation.workflow.StepAnswer
import java.sql.Connection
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
)

internal fun lockRun(
    c: Connection,
    run: UUID,
): LockedRun =
    c
        .query(
            "SELECT sealed_at IS NOT NULL, clock_timestamp() > deadline FROM automation.runs WHERE id = ? FOR UPDATE",
            run,
        ) { LockedRun(it.getBoolean(1), it.getBoolean(2)) }
        .single()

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
                row == null -> {
                    insert(c, run, path, step, instance, "started")
                    Entry.Perform(1)
                }
                step.retryable -> {
                    c.exec(
                        "UPDATE automation.effects SET attempt = attempt + 1, replica = ? WHERE run_id = ? AND step_path = ?",
                        replica,
                        run,
                        path,
                    )
                    Entry.Perform(row.attempt + 1)
                }
                else -> {
                    notConfirmed(c, run, path, row, OUTCOME_OK)
                    stepEntry(c, run, path, step, row.attempt, OUTCOME_OK)
                    Entry.Answered(OUTCOME_OK)
                }
            }
        }

    /** The step's answer. A row is finished at most once, and a sealed run changes no more. */
    fun finish(
        run: UUID,
        path: String,
        step: Step,
        attempt: Int,
        answer: StepAnswer,
    ): String {
        val outcome = if (answer is StepAnswer.Done) OUTCOME_OK else OUTCOME_FAILED
        val state =
            when {
                answer is StepAnswer.Done -> "finished"
                step.write -> "not_confirmed"
                else -> "failed"
            }
        val effect =
            when {
                !step.write -> null
                answer is StepAnswer.Done -> CONFIRMED
                else -> NOT_CONFIRMED
            }
        val detail = if (effect == NOT_CONFIRMED) why("target_error") else null
        db.readCommitted { c ->
            if (lockRun(c, run).sealed) {
                log.info("run {}: the answer of step {} came after the run was sealed", run, path)
                return@readCommitted
            }
            val finished =
                c.exec(
                    "UPDATE automation.effects SET state = ?, outcome = ?, effect = ?, effect_detail = ?::jsonb, " +
                        "output = ?::jsonb, error = ?, finished_at = clock_timestamp() " +
                        "WHERE run_id = ? AND step_path = ? AND state = 'started'",
                    state,
                    outcome,
                    effect,
                    detail?.toString(),
                    (answer as? StepAnswer.Done)?.output?.toString(),
                    (answer as? StepAnswer.Failed)?.message?.let(::storable),
                    run,
                    path,
                )
            if (finished == 1) stepEntry(c, run, path, step, attempt, outcome, answer.evaluation)
        }
        return outcome
    }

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

    /** The deadline has passed: nothing starts, and nothing already started is sent again. */
    private fun notPerformed(
        c: Connection,
        run: UUID,
        path: String,
        step: Step,
        instance: String,
        row: Row?,
    ): Entry {
        when {
            row == null -> insert(c, run, path, step, instance, "held")
            step.write -> notConfirmed(c, run, path, row, OUTCOME_FAILED)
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
        stepEntry(c, run, path, step, row?.attempt ?: 1, OUTCOME_FAILED)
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
            "INSERT INTO automation.effects (run_id, step_path, kind, operation, write, retryable, state, " +
                "engine_instance, replica) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            run,
            path,
            step.kind,
            step.operation,
            step.write,
            step.retryable,
            state,
            instance,
            replica,
        )
    }

    /** A write whose answer is lost: by an exception, else by the end of the process that sent it. */
    private fun notConfirmed(
        c: Connection,
        run: UUID,
        path: String,
        row: Row,
        outcome: String,
    ) {
        c.exec(
            "UPDATE automation.effects SET state = 'not_confirmed', effect = '$NOT_CONFIRMED', " +
                "effect_detail = ?::jsonb, outcome = ?, finished_at = clock_timestamp() " +
                "WHERE run_id = ? AND step_path = ?",
            why(if (row.error == null) "restart" else "no_answer").toString(),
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
                evaluation?.forEach { (name, value) -> put(name, value) }
            },
        )
    }

    private data class Row(
        val state: String,
        val outcome: String?,
        val attempt: Int,
        val effect: String?,
        val heldBy: String?,
        val error: String?,
        val output: JsonObject?,
    )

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

        internal fun why(reason: String) = JsonObject(mapOf("why" to JsonPrimitive(reason)))
    }
}
