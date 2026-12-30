// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.workflow.FailureCode
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/** What a called workflow ended with. */
sealed interface CalledEnd {
    /** The values of its `return`. */
    data class Returned(
        val output: JsonObject,
    ) : CalledEnd

    /** At an end that gives no value. */
    data object Plain : CalledEnd

    /**
     * It failed at the path [at]. [kind] is what the workflow's file calls the failure, and [message] is of an end that has
     * its own; without one the row of the step at that path says it.
     */
    data class Failed(
        val at: String,
        val kind: String,
        val message: String? = null,
        val code: FailureCode = FailureCode.OWN,
    ) : CalledEnd
}

/** What is kept of a row beside its end: [entry] is for the protocol, and [output] stays in the row. */
class Said(
    val entry: JsonObject,
    val output: JsonObject? = null,
)

/**
 * The rows of the steps that run another workflow, and those of the rounds of a loop. Nothing is performed at such a step
 * itself, so its row says only that the run is inside, and then what the called workflow ended with. As every row of the
 * journal it is a transaction of its own: the engine may come back to either end of the call, and finds what it wrote.
 * Only while a run is [starting] is it written on that transaction's connection, as a run's result is.
 */
class CalledRows(
    private val db: DataSource,
    private val replica: String,
    private val starting: () -> Connection? = { null },
) {
    private fun <T> onRun(block: (Connection) -> T): T {
        val own = starting()
        return if (own == null) db.readCommitted(block) else block(own)
    }

    /**
     * The run is about to enter the workflow that the step at [path] runs, or the round there. [output] is asked only when
     * there is something to write, and as at [end] the run is not locked meanwhile.
     */
    fun begin(
        run: UUID,
        path: String,
        instance: String,
        kind: String = WorkflowStep.DO,
        output: () -> JsonObject? = { null },
    ) {
        if (onRun { c -> over(c, run, path) }) return
        val kept = output()
        onRun { c -> if (!lockRun(c, run).sealed) insert(c, run, path, instance, kind, kept) }
    }

    /** Whether what failed at [path] was held: by a cancel, the deadline or the pause. Then the run ends, and no round goes on. */
    fun held(
        run: UUID,
        path: String,
    ): Boolean =
        onRun { c ->
            c
                .query(
                    "SELECT EXISTS (SELECT 1 FROM automation.effects f JOIN automation.effects e " +
                        "ON e.run_id = f.run_id " +
                        "AND e.step_path = coalesce(f.effect_detail ->> '$FAILED_AT', f.step_path) " +
                        "WHERE f.run_id = ? AND f.step_path = ? AND e.held_by IS NOT NULL)",
                    run,
                    path,
                ) { it.getBoolean(1) }
                .single()
        }

    /**
     * The called workflow has ended. A row has one end, and a sealed run changes no more. [end] and [record], which is for
     * the protocol, are asked only when the row has none; they may read a staged set, so the run is not locked meanwhile.
     */
    fun end(
        run: UUID,
        path: String,
        instance: String,
        end: () -> CalledEnd,
        kind: String = WorkflowStep.DO,
        record: () -> Said,
    ) {
        if (onRun { c -> over(c, run, path) }) return
        val ended = end()
        val said = record()
        onRun { c ->
            if (lockRun(c, run).sealed) return@onRun
            // A run that was inside before such a step had a row, comes here without one.
            insert(c, run, path, instance, kind, said.output)
            write(c, run, path, ended, said)
        }
    }

    /** What the engine goes on by. Without an end there is a sealed run, and it has nowhere to go. */
    fun outcome(
        run: UUID,
        path: String,
    ): String = onRun { c -> row(c, run, path)?.outcome } ?: OUTCOME_FAILED

    private fun over(
        c: Connection,
        run: UUID,
        path: String,
    ): Boolean =
        c
            .query(
                "SELECT sealed_at IS NOT NULL OR EXISTS (SELECT 1 FROM automation.effects e " +
                    "WHERE e.run_id = r.id AND e.step_path = ? AND e.state <> 'started') " +
                    "FROM automation.runs r WHERE r.id = ?",
                path,
                run,
            ) { it.getBoolean(1) }
            .single()

    private fun insert(
        c: Connection,
        run: UUID,
        path: String,
        instance: String,
        kind: String,
        output: JsonObject?,
    ) = c.exec(
        "INSERT INTO automation.effects (run_id, step_path, kind, write, retryable, state, attempt, engine_instance, " +
            "replica, output) VALUES (?, ?, ?, false, true, 'started', 1, ?, ?, ?::jsonb) " +
            "ON CONFLICT (run_id, step_path) DO NOTHING",
        run,
        path,
        kind,
        instance,
        replica,
        output?.toString(),
    )

    private class Told(
        val at: String,
        val error: String?,
        val code: String?,
        val kind: String?,
    )

    /** The failure as the row at its path has it: where it really was, when that is again a step that runs a workflow. */
    private fun told(
        c: Connection,
        run: UUID,
        failed: CalledEnd.Failed,
    ): Told {
        failed.message?.let {
            return Told(failed.at, it, failed.code.value, failed.kind.takeIf { kind -> kind != STEP })
        }
        return c
            .query(
                "SELECT coalesce(effect_detail ->> '$FAILED_AT', step_path), error, failure_code, failure_kind " +
                    "FROM automation.effects WHERE run_id = ? AND step_path = ?",
                run,
                failed.at,
            ) { Told(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
            .singleOrNull() ?: Told(failed.at, null, null, null)
    }

    private fun write(
        c: Connection,
        run: UUID,
        path: String,
        end: CalledEnd,
        said: Said,
    ) {
        val told = (end as? CalledEnd.Failed)?.let { told(c, run, it) }
        val outcome =
            when (end) {
                is CalledEnd.Failed -> OUTCOME_FAILED
                is CalledEnd.Returned -> OUTCOME_OK
                CalledEnd.Plain -> if (stopped(c, run, path)) OUTCOME_END else OUTCOME_OK
            }
        val at = told?.let { mapOf(FAILED_AT to JsonPrimitive(it.at)) }.orEmpty()
        val written =
            c.exec(
                "UPDATE automation.effects SET state = ?, outcome = ?, output = coalesce(?::jsonb, output), " +
                    "error = ?, failure_code = ?, failure_kind = ?, effect_detail = ?::jsonb, " +
                    "finished_at = clock_timestamp() " +
                    "WHERE run_id = ? AND step_path = ? AND state = 'started'",
                if (told == null) "finished" else "failed",
                outcome,
                ((end as? CalledEnd.Returned)?.output ?: said.output)?.toString(),
                told?.error?.let(::storable),
                told?.code,
                told?.kind,
                at.takeIf { it.isNotEmpty() }?.let { JsonObject(it).toString() },
                run,
                path,
            )
        if (written == 1) stepEntry(c, run, path, 1, outcome, JsonObject(said.entry + at))
    }

    /**
     * Whether a step of the called workflow, or of the round, has ended it, as a write does that has to wait for somebody.
     * One in a loop inside has ended only its own round.
     */
    private fun stopped(
        c: Connection,
        run: UUID,
        path: String,
    ): Boolean =
        c
            .query(
                "SELECT EXISTS (SELECT 1 FROM automation.effects " +
                    "WHERE run_id = ? AND outcome = '$OUTCOME_END' AND starts_with(step_path, ?) " +
                    "AND strpos(substr(step_path, length(?) + 1), '[') = 0)",
                run,
                "$path/",
                "$path/",
            ) { it.getBoolean(1) }
            .single()

    companion object {
        /** In `effect_detail` of such a row, which has no effect: the path of what failed. */
        const val FAILED_AT = "failedAt"
        private const val STEP = "step"
    }
}
