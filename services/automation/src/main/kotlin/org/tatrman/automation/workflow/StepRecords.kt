// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.journal.query
import java.sql.Connection
import java.util.UUID

/** What the protocol has of a run's decisions. */
internal object StepRecords {
    /**
     * The entry of the decision at [path] that counted, null when there is none. It has the step's outcome; one that came
     * beside it has not.
     */
    fun decision(
        c: Connection,
        run: UUID,
        path: String,
    ): JsonObject? =
        c
            .query(
                "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = 'step' " +
                    "AND payload ->> 'step' = ? AND payload ->> 'kind' = 'decide' " +
                    "AND jsonb_exists(payload, 'outcome') " +
                    "ORDER BY jsonb_exists(payload, 'recipe') DESC, seq DESC LIMIT 1",
                run,
                path,
            ) { Json.parseToJsonElement(it.getString(1)).jsonObject }
            .singleOrNull()

    /** The rows of each part that are in the [record] itself; null when none are. */
    fun inputs(record: JsonObject): JsonObject? =
        (record["inputs"] as? JsonObject)?.takeUnless { it["notKept"] is JsonPrimitive }

    /** Where the rows of a decision without a key are; null when they were not kept. */
    fun staged(record: JsonObject): JsonObject? = (record[DecideStep.INPUTS] as? JsonObject)?.takeIf { "ref" in it }
}
