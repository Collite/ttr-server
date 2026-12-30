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
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.Cause
import org.tatrman.automation.journal.LockedRun
import org.tatrman.automation.journal.OUTCOME_OK
import org.tatrman.automation.journal.endOpenWrites
import org.tatrman.automation.journal.ending
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.lockRun
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.journal.storable
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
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
            val read = returned?.let { runCatching { it(c) }.onFailure { e -> if (e is SQLException) throw e } }
            val state = lockRun(c, run)
            if (state.sealed) return@onRun
            val cause = state.ending ?: Cause.DEADLINE
            endOpenWrites(c, run, cause, if (state.late || kind == Cause.DEADLINE.kind) "deadline" else "no_answer")
            var failure = failure(steps(c, run), kind, step, state, message)
            var values: JsonObject? = null
            if (failure == null && read != null) {
                try {
                    values = read.getOrThrow()
                } catch (e: ValueException) {
                    failure = Failure(step, STEP, storable(FailureTexts.read(e.message.orEmpty(), e.code)))
                }
            }
            val result = result(c, run, failure, values)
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
    )

    /**
     * The reason the workflow names is refined from the ledger. A cancel wins over everything. A step that was held ends the
     * run by what held it, and a run past its deadline is never done. No text from outside is in it ([FailureTexts]).
     * A failure inside a called workflow is named by where it was and as it was there, a `fail` of a text among them. That
     * one ends the run whichever end comes here, for nothing goes on after it.
     */
    private fun failure(
        steps: List<StepRow>,
        end: String?,
        at: String?,
        run: LockedRun,
        message: String?,
    ): Failure? {
        val ended = steps.firstOrNull { it.failedAt != null && it.kind == FAIL }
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
                "effect_detail ->> '${CalledRows.FAILED_AT}' FROM automation.effects " +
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
            )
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

    /** `result/v1`. What no step can fill yet (rounds) is there and empty. */
    private fun result(
        c: Connection,
        run: UUID,
        failure: Failure?,
        /** Null for a run that ended without a `return`: at a write that waits for a person. */
        returned: JsonObject?,
    ): JsonObject {
        val effects =
            c.query(
                "SELECT step_path, operation, effect, effect_detail::text, " +
                    // The author of a workflow says with its `return` what a caller sees; a direct call has no author.
                    "CASE WHEN (SELECT kind FROM automation.runs WHERE id = run_id) <> '$RUN_KIND_WORKFLOW' " +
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
        val status =
            if (failure != null) {
                "failed"
            } else if (refused.isEmpty()) {
                "done"
            } else {
                PARTIAL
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
                        row.getString(8) != RUN_KIND_WORKFLOW -> row.getString(8) to row.getString(7)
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
                    put("rounds", JsonArray(emptyList()))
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

        /** The status of a run that reached its end with candidates that got no route. */
        private const val PARTIAL = "partial"
    }
}
