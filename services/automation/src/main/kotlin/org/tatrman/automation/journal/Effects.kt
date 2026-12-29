// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.automation.workflow.StepAnswer
import java.sql.Connection
import java.util.UUID

/** What a row says of a write's sends that have come to an end. */
internal data class KnownSends(
    /** By a send's number: null when it never left, else why its answer is lost. A send that nobody spoke of is not here. */
    val told: Map<Int, String?> = emptyMap(),
    /** What the last send met, for the protocol. */
    val met: JsonObject? = null,
    /** The code of the last send, when it is known not to have left. */
    val code: FailureCode? = null,
) {
    fun neverLeft(attempt: Int) = attempt in told && told[attempt] == null

    /** [answer] is what send [attempt] came to; it may come late, after what a later send met. */
    fun after(
        attempt: Int,
        answer: StepAnswer,
    ): KnownSends {
        val notSent = answer as? StepAnswer.NotSent
        val lost =
            (answer as? StepAnswer.Wrote)
                ?.detail
                ?.get("why")
                ?.jsonPrimitive
                ?.content
        val all = told + (attempt to if (notSent != null) null else lost ?: NO_ANSWER)
        // What a later send met stays.
        if (told.keys.any { it > attempt }) return copy(told = all)
        return KnownSends(all, answer.evaluation ?: notSent?.let { message(it.message) }, notSent?.code)
    }

    /** An exception ended an entry; [lost] is the send whose answer it lost, null when none was out. */
    fun broke(lost: Int?) = copy(told = if (lost == null) told else told + (lost to NO_ANSWER))

    /** "neverLeft" and "why" say the same to a version before this one, as far as it can read it. */
    fun json(): JsonObject =
        buildJsonObject {
            put("neverLeft", generateSequence(1) { it + 1 }.takeWhile(::neverLeft).count())
            told
                .toSortedMap()
                .values
                .firstNotNullOfOrNull { it }
                ?.let { put("why", it) }
            put("told", JsonObject(told.map { (attempt, why) -> "$attempt" to JsonPrimitive(why) }.toMap()))
            met?.let { put("met", it) }
            code?.let { put("code", it.value) }
        }

    companion object {
        const val NO_ANSWER = "no_answer"

        /**
         * The row's [text]. Without one, an older version wrote the row: of its sends, [attempt] in number, an [error] says
         * that the first one lost its answer.
         */
        fun of(
            text: String?,
            attempt: Int,
            error: String?,
        ): KnownSends {
            if (text == null) return KnownSends(if (attempt > 0 && error != null) mapOf(1 to NO_ANSWER) else emptyMap())
            val sends = Json.parseToJsonElement(text).jsonObject
            val told =
                sends["told"]?.jsonObject?.entries?.associate { (attempt, why) ->
                    attempt.toInt() to why.jsonPrimitive.contentOrNull
                } ?: before(sends)
            return KnownSends(
                told,
                sends["met"]?.jsonObject,
                sends["code"]?.let { FailureCode.stored(it.jsonPrimitive.content) },
            )
        }

        /** What the version before this one wrote: the first sends that never left, and one reason. */
        private fun before(sends: JsonObject): Map<Int, String?> {
            val never = sends.getValue("neverLeft").jsonPrimitive.int
            val why = sends["why"]?.jsonPrimitive?.content
            return (1..never).associateWith { null } + listOfNotNull(why?.let { never + 1 to it })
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
    /** The first send that may have run; null when there is none. */
    private val lost: Int? get() = (1..attempt).firstOrNull { !sends.neverLeft(it) }

    /** Why the first send that may have run is not confirmed, as far as the row says it. */
    private val told: String? get() = sends.told[lost]

    /** The same for an entry that finds the row: a send that nobody spoke of ended with its process. */
    val whyUnconfirmed: String get() = told ?: RESTART

    /** The step's answer when it was sent and every send is known not to have left, by the last of them. Null otherwise. */
    val notSent: StepAnswer.NotSent?
        get() =
            if (attempt == 0 || lost != null) {
                null
            } else {
                val message = (sends.met?.get("message") as? JsonPrimitive)?.content ?: "the call was not sent"
                StepAnswer.NotSent(message, sends.code ?: FailureCode.of(null))
            }

    /**
     * Null when no send has left. Otherwise why the write is not confirmed, by the first loss; [inFlight] when only its last
     * send may have run. An entry says what a send met before it sends again: one that nobody spoke of ended with its process.
     */
    fun unconfirmed(inFlight: String): JsonObject? =
        lost?.let { Journal.why(told ?: if (it < attempt) RESTART else inFlight) }

    /**
     * The answer of an entry that ended without one because the memory ran out: the step fails, and is not entered again.
     * [own] is the number of the entry's last send. What was sent and not answered may have run. What became of the entry's
     * own sends is in the row by now, so one that nobody spoke of ended with another process.
     */
    fun outOfMemory(
        write: Boolean,
        own: Int,
    ): StepAnswer {
        val failed = StepAnswer.Failed(FailureTexts.OUT_OF_MEMORY, FailureCode.OWN)
        if (!write) return failed
        if (lost == null) return StepAnswer.NotSent(failed.message, failed.code, own = own)
        return StepAnswer.Wrote(Journal.NOT_CONFIRMED, Journal.why(whyUnconfirmed), failure = failed, own = own)
    }

    private companion object {
        const val RESTART = "restart"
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
                KnownSends.of(it.getString(10), it.getInt(5), it.getString(8)),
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
