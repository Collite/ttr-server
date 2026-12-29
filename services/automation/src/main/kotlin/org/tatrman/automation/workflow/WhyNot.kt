// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.bundle.PreviewPerson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.AutomationException
import org.tatrman.automation.api.ErrorCode
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.journal.NUL
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.staging.StagingStore
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Semaphore
import javax.sql.DataSource

/**
 * Why a candidate got the route it has, and no other: the decision of a step is made again, by the statement of the
 * bundle its run is pinned to, over the rows that its protocol or the staging store kept. Nothing is read from the data's
 * own databases.
 */
class WhyNot(
    private val db: DataSource,
    private val bundle: (String) -> Bundle?,
    private val decisions: Decisions,
    /** The longest one evaluation may take. */
    private val timeout: Duration,
    private val staging: StagingStore,
) {
    /** Whether [run] is a trial that [client] asked for and whose preview is [person]'s. */
    fun isTrialOf(
        run: UUID,
        client: String,
        person: PreviewPerson,
    ): Boolean =
        db.readCommitted { c ->
            c
                .query(
                    "SELECT EXISTS (SELECT 1 FROM automation.runs WHERE id = ? AND kind = 'workflow' AND client = ? " +
                        "AND slot IS NOT NULL AND slot_issuer = ? AND slot_subject = ?)",
                    run,
                    client,
                    person.issuer,
                    person.subject,
                ) { it.getBoolean(1) }
                .single()
        }

    /** The kept rows of one answer are in memory several times, so that there is one at a time. */
    private val place = Semaphore(1)

    /** Null when there is no such workflow run. [key] is the candidate's, as JSON. */
    fun of(
        run: UUID,
        path: String,
        key: String,
    ): JsonObject? {
        val asked = parsed(key)
        // Nobody waits here: it is a request's thread.
        if (!place.tryAcquire()) refuse(RequestErrorCode.WHY_BUSY, "another such question is being answered; ask again")
        try {
            return answer(run, path, asked)
        } finally {
            place.release()
        }
    }

    private fun answer(
        run: UUID,
        path: String,
        asked: JsonObject,
    ): JsonObject? {
        val (pinned, released, record) = db.readCommitted { c -> stored(c, run, path) } ?: return null
        if (record == null) refuse(RequestErrorCode.STEP_UNKNOWN, "the run has no decision at this step")
        // One asked with an empty key read nothing: no rows were kept.
        val batch = StepRecords.staged(record)
        if ("key" !in record && batch == null) notKept()
        val name = record.getValue("recipe").let { (it as JsonPrimitive).content }
        val recipe =
            pinned
                ?.let(bundle)
                ?.pieces
                ?.get(name)
                ?.recipe ?: notKept()
        val kept =
            if (batch == null) {
                RecordedDecision(name, recipe, record).also { if (!it.isOf(asked)) unknown() }
            } else {
                if (released) throw StagedSets.released()
                RecordedDecision(name, recipe, record, BatchInputs.tables(StagedSets.read(staging, batch)))
            }
        val candidate = if (batch == null) kept.key else kept.candidate(asked) ?: unknown()
        val again =
            try {
                decisions.again(kept, candidate, timeout) ?: notKept()
            } catch (e: NotDecided) {
                throw AutomationException(ErrorCode.INTERNAL, e.message.orEmpty())
            } catch (e: SQLException) {
                // The only one that is not made a NotDecided.
                throw AutomationException(ErrorCode.INTERNAL, "the service had no memory left to decide again")
            }
        if (!again.found) unknown()
        return buildJsonObject {
            put("run", run.toString())
            put("step", path)
            put("key", record["key"] ?: again.candidate())
            // As the run's result has them, without the remarks: one for each row that counted, or the reason there is none.
            again.verdicts.summary().forEach { (part, verdicts) -> put(part, verdicts) }
            put("explain", again.explained.firstOrNull()?.second ?: JsonNull)
        }
    }

    /** The key as the decision had it, and not as it was asked for. */
    private fun Decided.candidate(): JsonElement = verdicts.rows.first().candidate

    /** Of a run: its bundle, whether its staged sets are released, and what the protocol has of the decision at a path. */
    private data class Stored(
        val bundle: String?,
        val released: Boolean,
        val record: JsonObject?,
    )

    /** Null when there is no such run. */
    private fun stored(
        c: java.sql.Connection,
        run: UUID,
        path: String,
    ): Stored? {
        val stored =
            c
                .query(
                    "SELECT bundle_id, staging_released_at IS NOT NULL FROM automation.runs " +
                        "WHERE id = ? AND kind = 'workflow'",
                    run,
                ) { Stored(it.getString(1), it.getBoolean(2), null) }
                .singleOrNull() ?: return null
        return if (NUL in path) stored else stored.copy(record = StepRecords.decision(c, run, path))
    }

    private fun parsed(key: String): JsonObject {
        val json: JsonElement? = runCatching { Json.parseToJsonElement(key) }.getOrNull()
        if (json !is JsonObject) {
            throw AutomationException(ErrorCode.BAD_REQUEST, "key must be the candidate's key, a JSON object")
        }
        return json
    }

    private fun unknown(): Nothing =
        refuse(RequestErrorCode.CANDIDATE_UNKNOWN, "the step decided about no candidate with this key")

    private fun notKept(): Nothing =
        refuse(RequestErrorCode.INPUTS_NOT_KEPT, "the rows this decision was made from were not kept")

    private fun refuse(
        code: RequestErrorCode,
        message: String,
    ): Nothing = throw RequestRefused(code, message)
}
