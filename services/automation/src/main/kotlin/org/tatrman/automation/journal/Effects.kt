// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.automation.workflow.StepAnswer
import java.sql.Connection
import java.util.UUID

/** What a row says of a write's sends that have come to an end. A row of an older version of the service says nothing. */
internal data class KnownSends(
    /** The sends from the first to this one are known not to have left. */
    val neverLeft: Int = 0,
    /** Why the first send that may have run is not confirmed; null when none is known to be such. */
    val why: String? = null,
    /** What the last send met, for the protocol. */
    val met: JsonObject? = null,
    /** The code of the last send, when it is known not to have left. */
    val code: String? = null,
) {
    /** [answer] is what send [attempt] came to. A gap before it stays one: the send in it may still be on its way. */
    fun after(
        attempt: Int,
        answer: StepAnswer,
    ): KnownSends {
        val met = answer.evaluation ?: (answer as? StepAnswer.NotSent)?.let { message(it.message) }
        return if (answer is StepAnswer.NotSent) {
            copy(neverLeft = if (attempt == neverLeft + 1) attempt else neverLeft, met = met, code = answer.code)
        } else {
            val lost =
                (answer as? StepAnswer.Wrote)
                    ?.detail
                    ?.get("why")
                    ?.jsonPrimitive
                    ?.content
            copy(why = why ?: lost ?: "no_answer", met = met)
        }
    }

    fun json(): JsonObject =
        buildJsonObject {
            put("neverLeft", neverLeft)
            why?.let { put("why", it) }
            met?.let { put("met", it) }
            code?.let { put("code", it) }
        }

    companion object {
        fun of(text: String?): KnownSends {
            val sends = text?.let { Json.parseToJsonElement(it).jsonObject } ?: return KnownSends()
            return KnownSends(
                sends.getValue("neverLeft").jsonPrimitive.int,
                sends["why"]?.jsonPrimitive?.content,
                sends["met"]?.jsonObject,
                sends["code"]?.jsonPrimitive?.content,
            )
        }

        private fun message(text: String) = JsonObject(mapOf("message" to JsonPrimitive(storable(text))))
    }
}

/** A row of the journal. */
internal data class Row(
    val kind: String,
    val operation: String?,
    val state: String,
    val outcome: String?,
    val attempt: Int,
    val effect: String?,
    val heldBy: String?,
    val error: String?,
    val output: JsonObject?,
    val sends: KnownSends,
) {
    /** What the answer of an earlier send was lost by: what is known of it, an exception, or the end of its process. */
    val whyUnconfirmed: String get() = sends.why ?: if (error == null) "restart" else "no_answer"

    /** The step's answer when it was sent and every send is known not to have left, by the last of them. Null otherwise. */
    val notSent: StepAnswer.NotSent?
        get() =
            if (attempt == 0 || sends.neverLeft != attempt) {
                null
            } else {
                val message = (sends.met?.get("message") as? JsonPrimitive)?.content ?: "the call was not sent"
                StepAnswer.NotSent(message, code = sends.code ?: FailureTexts.STEP_BROKEN)
            }

    /**
     * Null when no send has left. Otherwise why the write is not confirmed; [inFlight] when only its last send may have run.
     * An entry says what a send met before it sends again: one that nobody spoke of ended with its process.
     */
    fun unconfirmed(inFlight: String): JsonObject? =
        when {
            sends.neverLeft == attempt -> null
            sends.why != null || error != null || attempt > sends.neverLeft + 1 -> Journal.why(whyUnconfirmed)
            else -> Journal.why(inFlight)
        }
}

internal fun row(
    c: Connection,
    run: UUID,
    path: String,
): Row? =
    c
        .query(
            "SELECT kind, operation, state, outcome, attempt, effect, held_by, error, output::text, sends::text " +
                "FROM automation.effects WHERE run_id = ? AND step_path = ?",
            run,
            path,
        ) {
            Row(
                it.getString(1),
                it.getString(2),
                it.getString(3),
                it.getString(4),
                it.getInt(5),
                it.getString(6),
                it.getString(7),
                it.getString(8),
                it.getString(9)?.let { output -> Json.parseToJsonElement(output).jsonObject },
                KnownSends.of(it.getString(10)),
            )
        }.firstOrNull()

/** A step's entry of the protocol, from its row; the caller holds the run's row. */
internal fun stepEntry(
    c: Connection,
    run: UUID,
    path: String,
    attempt: Int,
    outcome: String?,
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
            put("kind", row.kind)
            row.operation?.let { put("operation", it) }
            put("state", row.state)
            outcome?.let { put("outcome", it) }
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

/**
 * The writes that a run's seal finds open, each ended by what its row says: one that never left is held by [cause] and has no
 * effect. Any other is not confirmed, by what its answer was lost by, or by [inFlight] when only its last send is out.
 */
internal fun endOpenWrites(
    c: Connection,
    run: UUID,
    cause: Cause,
    inFlight: String,
) = c
    .query(
        "SELECT step_path FROM automation.effects WHERE run_id = ? AND write AND state IN ('started', 'accepted') " +
            "ORDER BY started_at, step_path",
        run,
    ) { it.getString(1) }
    .forEach { path ->
        val open = checkNotNull(row(c, run, path))
        val why = open.unconfirmed(inFlight)
        if (why == null) {
            c.exec(
                "UPDATE automation.effects SET state = 'held', held_by = ?, outcome = '$OUTCOME_FAILED', " +
                    "finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ?",
                cause.heldBy,
                run,
                path,
            )
        } else {
            c.exec(
                "UPDATE automation.effects SET state = 'not_confirmed', effect = '${Journal.NOT_CONFIRMED}', " +
                    "effect_detail = ?::jsonb, finished_at = clock_timestamp() WHERE run_id = ? AND step_path = ?",
                why.toString(),
                run,
                path,
            )
        }
        stepEntry(c, run, path, open.attempt, OUTCOME_FAILED.takeIf { why == null }, open.sends.met)
    }
