// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import org.tatrman.automation.journal.query
import java.sql.Connection
import java.util.UUID

/**
 * What the protocol has of a run's decisions. The rows that a decision by a key was given are in its entry and may be many:
 * an entry comes without them and says how large they are, and they are read by themselves.
 */
internal object StepRecords {
    /** In a step's entry: what an LLM was asked, and what it answered. */
    const val LLM_CALLS = "llmCalls"

    class Decision(
        /** Of its entry, among those of its run. */
        val seq: Long,
        /** Without the rows, without what the decision explains, and without what an LLM was asked. */
        val record: JsonObject,
        /**
         * The relations that an LLM answered, which stand among the rows that were read; null when none was asked. It is
         * empty when the record does not say it, for it was too large to be kept.
         */
        val typed: Set<String>?,
        /** Whether it says anything of rows that it was given. */
        val hadInputs: Boolean,
        /** The size of the rows that are in the entry, as text; null when none are. */
        val inputBytes: Long?,
    ) {
        /** Where the rows of a decision without a key are; null when they were not kept. */
        val staged: JsonObject? = (record[DecideStep.INPUTS] as? JsonObject)?.takeIf { "ref" in it }

        /** Which of the rows are a set that another step answered. */
        val given: Set<String> =
            (record[Decisions.GIVEN] as? JsonArray)
                .orEmpty()
                .map { ((it as JsonObject).getValue("part") as JsonPrimitive).content }
                .toSet()

        /** The size of the rows wherever they are kept; null when they are not. */
        val keptBytes: Long? get() = inputBytes ?: staged?.let(::bytes)
    }

    /** How large the object at [reference] is. */
    fun bytes(reference: JsonObject): Long = (reference.getValue("bytes") as JsonPrimitive).long

    /**
     * The entry of the decision at [path] that counted, null when there is none. It has the step's outcome; one that came
     * beside it has not.
     */
    fun decision(
        c: Connection,
        run: UUID,
        path: String,
    ): Decision? =
        c
            .query(
                "SELECT seq, (payload - 'inputs' - 'explain' - '$LLM_CALLS')::text, " +
                    "CASE WHEN jsonb_exists(payload, '$LLM_CALLS') " +
                    "THEN jsonb_path_query_array(payload, '$.$LLM_CALLS[*].relation')::text END, " +
                    "jsonb_exists(payload, 'inputs') OR jsonb_exists(payload, '${DecideStep.INPUTS}'), " +
                    // What says why there are none is no part: a part is an object.
                    "CASE WHEN jsonb_typeof(payload -> 'inputs') = 'object' " +
                    "AND coalesce(jsonb_typeof(payload -> 'inputs' -> 'notKept'), 'object') = 'object' " +
                    "THEN octet_length((payload -> 'inputs')::text) END " +
                    "FROM automation.run_protocol WHERE run = ? AND section = 'step' " +
                    "AND payload ->> 'step' = ? AND payload ->> 'kind' = 'decide' " +
                    "AND jsonb_exists(payload, 'outcome') " +
                    "ORDER BY jsonb_exists(payload, 'recipe') DESC, seq DESC LIMIT 1",
                run,
                path,
            ) {
                Decision(
                    it.getLong(1),
                    json(it.getString(2)),
                    it.getString(3)?.let(::names),
                    it.getBoolean(4),
                    it.getLong(5).takeUnless { _ -> it.wasNull() },
                )
            }.singleOrNull()

    /** The rows of each part that are in the [record] itself; null when none are. */
    fun inputs(record: JsonObject): JsonObject? =
        (record["inputs"] as? JsonObject)?.takeUnless { it["notKept"] is JsonPrimitive }

    /** The rows of each part that are in the entry [seq]; null when the entry is not there any more. */
    fun inputs(
        c: Connection,
        run: UUID,
        seq: Long,
    ): JsonObject? =
        c
            .query(
                "SELECT (payload -> 'inputs')::text FROM automation.run_protocol WHERE run = ? AND section = 'step' AND seq = ?",
                run,
                seq,
            ) { it.getString(1)?.let(::json) }
            .singleOrNull()

    /** The calls of the run that asked an LLM. */
    fun askedLlm(
        c: Connection,
        run: UUID,
    ): Set<String> =
        c
            .query(
                "SELECT DISTINCT payload ->> 'step' FROM automation.run_protocol WHERE run = ? AND section = 'step' " +
                    "AND payload ->> 'kind' = 'call' AND jsonb_exists(payload, '$LLM_CALLS')",
                run,
            ) { it.getString(1) }
            .toSet()

    /** The steps that were entered after a write that the dry run skipped. */
    fun afterSkippedWrite(
        c: Connection,
        run: UUID,
    ): Set<String> =
        c
            .query(
                "SELECT DISTINCT payload ->> 'step' FROM automation.run_protocol WHERE run = ? AND section = 'step' " +
                    "AND payload ->> 'afterSkippedWrite' = 'true'",
                run,
            ) { it.getString(1) }
            .toSet()

    private fun names(text: String): Set<String> =
        Json
            .parseToJsonElement(text)
            .jsonArray
            .map { (it as JsonPrimitive).content }
            .toSet()

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
}
