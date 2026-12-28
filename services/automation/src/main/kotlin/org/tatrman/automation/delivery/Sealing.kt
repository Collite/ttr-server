// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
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
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.automation.workflow.ValueException
import java.sql.Connection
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
            val state = lockRun(c, run)
            if (state.sealed) return@onRun
            val cause = state.ending ?: Cause.DEADLINE
            endOpenWrites(c, run, cause, if (state.late || kind == Cause.DEADLINE.kind) "deadline" else "no_answer")
            var failure = failure(steps(c, run), kind, step, state, message)
            var values = JsonObject(emptyMap())
            if (failure == null && returned != null) {
                try {
                    values = returned(c)
                } catch (e: ValueException) {
                    failure = Failure(step, STEP, storable(FailureTexts.read(e.message.orEmpty(), e.code)))
                }
            }
            val result = result(c, run, failure, values)
            c.exec(
                "UPDATE automation.runs SET status = ?, partial = false, result = r.body, " +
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
        val code: FailureCode,
    )

    /**
     * The reason the workflow names is refined from the ledger. A cancel wins over everything. A step that was held ends the
     * run by what held it, and a run past its deadline is never done. No text from outside is in it ([FailureTexts]).
     */
    private fun failure(
        steps: List<StepRow>,
        kind: String?,
        step: String?,
        run: LockedRun,
        message: String?,
    ): Failure? {
        val row = steps.firstOrNull { it.path == step }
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
                val broken = steps.lastOrNull { it.error != null && it.outcome != OUTCOME_OK }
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
                kind?.let { Failure(step, it, error ?: message ?: "step $step failed") }
            }
        }
    }

    private fun steps(
        c: Connection,
        run: UUID,
    ): List<StepRow> =
        c.query(
            "SELECT step_path, outcome, held_by, error, failure_code FROM automation.effects WHERE run_id = ? " +
                "ORDER BY started_at, step_path",
            run,
        ) {
            StepRow(
                it.getString(1),
                it.getString(2),
                it.getString(3),
                it.getString(4),
                FailureCode.stored(it.getString(5)),
            )
        }

    /** `result/v1`. What no step can fill yet (decisions, refused candidates, rounds) is there and empty. */
    private fun result(
        c: Connection,
        run: UUID,
        failure: Failure?,
        returned: JsonObject,
    ): JsonObject {
        val effects =
            c.query(
                "SELECT step_path, operation, effect, effect_detail::text FROM automation.effects " +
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
                }
            }
        return c
            .query(
                "SELECT request_id, workflow, key::text, dry_run, started_at, clock_timestamp() " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) { row ->
                buildJsonObject {
                    put("schema", "result/v1")
                    put("runId", run.toString())
                    put("requestId", row.getString(1))
                    put("workflow", row.getString(2))
                    put("key", Json.parseToJsonElement(row.getString(3)))
                    put("status", if (failure == null) "done" else "failed")
                    put("dryRun", row.getBoolean(4))
                    put("startedAt", instant(row.getObject(5, OffsetDateTime::class.java)))
                    put("sealedAt", instant(row.getObject(6, OffsetDateTime::class.java)))
                    if (failure == null) put("returned", returned)
                    put("decisions", JsonArray(emptyList()))
                    put("refused", JsonArray(emptyList()))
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

    private companion object {
        const val STEP = "step"
    }
}
