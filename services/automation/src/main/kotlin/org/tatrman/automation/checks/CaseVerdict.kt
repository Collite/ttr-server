// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.checks

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tatrman.automation.journal.Cause
import org.tatrman.automation.journal.query
import org.tatrman.automation.workflow.FailureCode
import org.tatrman.automation.workflow.FailureTexts
import org.tatrman.ttrp.cases.CaseValue
import org.tatrman.ttrp.cases.RunCase
import java.sql.Connection
import java.util.UUID

/** What came of one case. */
internal class CaseVerdict(
    /** Null when something else than the piece ended the run; [reason] says what. */
    val passed: Boolean?,
    val reason: String? = null,
    val diff: JsonObject = JsonObject(emptyMap()),
    /** The reads that the case has under another name. */
    val readsByColumns: List<JsonObject> = emptyList(),
) {
    companion object {
        /** Of the sealed [run], which was one of [case]. */
        fun of(
            c: Connection,
            run: UUID,
            case: RunCase,
        ): CaseVerdict {
            val result = result(c, run)
            undecided(c, run, result)?.let { return CaseVerdict(null, it) }
            val notes = notes(c, run)
            val byColumns =
                notes.flatMap { it[CaseAnswers.BY_COLUMNS]?.jsonArray.orEmpty() }.map { it.jsonObject }
            // The run may have come to the end that the case expects, and still not by the case's answers alone.
            notes.firstNotNullOfOrNull { it[CaseAnswers.LACKS] as? JsonPrimitive }?.let {
                return CaseVerdict(false, it.content, readsByColumns = byColumns)
            }
            val diff = CaseComparison.differences(case.result, result, returned(case))
            return CaseVerdict(diff.isEmpty(), diff = diff, readsByColumns = byColumns)
        }

        private fun result(
            c: Connection,
            run: UUID,
        ): JsonObject =
            c
                .query("SELECT result::text FROM automation.runs WHERE id = ?", run) {
                    Json.parseToJsonElement(it.getString(1)).jsonObject
                }.single()

        /** What the answers of the case said beside themselves, in the order of the steps. */
        private fun notes(
            c: Connection,
            run: UUID,
        ): List<JsonObject> =
            c.query(
                "SELECT (payload -> '${CaseAnswers.CASE}')::text FROM automation.run_protocol " +
                    "WHERE run = ? AND section = 'step' AND payload -> '${CaseAnswers.CASE}' IS NOT NULL ORDER BY seq",
                run,
            ) { Json.parseToJsonElement(it.getString(1)).jsonObject }

        /** The steps for which the case says that the operation gave a code. */
        private fun returned(case: RunCase): Set<String> =
            case.responses.fields
                .filterValues { answer ->
                    val outcome = (answer as? CaseValue.Fields)?.fields?.get("outcome")
                    (outcome as? CaseValue.Text)?.text == "Returned"
                }.keys

        /**
         * Why the run says nothing of the piece; null when it does. A failure of a step does: it comes from the case itself,
         * but for the staging store, which is the service's own, and for the memory.
         */
        private fun undecided(
            c: Connection,
            run: UUID,
            result: JsonObject,
        ): String? {
            val failure = result["failure"] as? JsonObject
            val message = failure.text("message")
            when (failure.text("kind")) {
                Cause.CANCEL.kind -> return "the run was cancelled"
                Cause.DEADLINE.kind -> return "the run did not end before its deadline"
                Cause.PAUSE.kind -> return "the pause of the service ended the run"
            }
            if (message == FailureTexts.OUT_OF_MEMORY) return message
            // Of the rounds too: their failures are not the run's. A step that is open yet, or has passed since, is none.
            return c
                .query(
                    "SELECT step_path, failure_code = ? FROM automation.effects " +
                        "WHERE run_id = ? AND outcome = 'failed' " +
                        "AND (NOT write AND failure_code = ? OR failure_code = ? AND error = ?) " +
                        "ORDER BY finished_at, step_path LIMIT 1",
                    FailureTexts.STAGING_FAILED,
                    run,
                    FailureTexts.STAGING_FAILED,
                    FailureCode.OWN.value,
                    FailureTexts.OUT_OF_MEMORY,
                ) {
                    val step = it.getString(1)
                    if (it.getBoolean(2)) {
                        "the staging store did not keep or give back the rows of the step $step"
                    } else {
                        "${FailureTexts.OUT_OF_MEMORY} $step"
                    }
                }.singleOrNull()
        }

        private fun JsonObject?.text(name: String): String? = (this?.get(name) as? JsonPrimitive)?.contentOrNull
    }
}
