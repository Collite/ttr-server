// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.OUTCOME_OK
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.staging.StagingStore
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource

/**
 * A dry run as a golden case: the piece, the request, for each step that read something the rows it was given, and what came
 * of it. Everything is what the run itself has kept; nothing is read again.
 */
class RunCases(
    private val db: DataSource,
    private val staging: StagingStore,
    /** The size of the largest case, as text. */
    private val maxBytes: Long,
) {
    /** The case as JSON. Whether the caller may read the [run] is asked before this. */
    fun of(run: UUID): String {
        val stored = db.readCommitted { c -> stored(c, run) }
        if (stored.released && stored.answers.any { it is Answer.Set || it is Answer.Batch }) {
            throw StagedSets.released()
        }
        val text = Text(maxBytes)
        text.fields {
            field("piece") { add(stored.piece) }
            field("request") { add(stored.request) }
            field("responses") { fields { stored.answers.forEach { field(it.path) { answer(it) } } } }
            field("result") { add(stored.result) }
        }
        return text.whole() ?: unavailable("its case has ${text.bytes} bytes, and at most $maxBytes are given")
    }

    /** What one step was answered. */
    private sealed interface Answer {
        val path: String

        /** A write that was skipped: nobody knows what would have become of it. */
        class Skipped(
            override val path: String,
        ) : Answer

        /** The set that a call read. */
        class Set(
            override val path: String,
            val reference: JsonObject,
        ) : Answer

        /** The rows of a decision by a key. */
        class Keyed(
            override val path: String,
            val inputs: JsonObject,
        ) : Answer

        /** The rows of a decision about every candidate. */
        class Batch(
            override val path: String,
            val reference: JsonObject,
        ) : Answer
    }

    private class Stored(
        val piece: JsonObject,
        val request: JsonObject,
        val answers: List<Answer>,
        val result: JsonObject,
        val released: Boolean,
    )

    private fun stored(
        c: Connection,
        run: UUID,
    ): Stored =
        c
            .query(
                "SELECT kind, recipe, workflow, workflow_fp, dry_run, result::text, staging_released_at IS NOT NULL " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) { row ->
                if (row.getString(1) != RUN_KIND_WORKFLOW) unavailable("it is a direct call")
                val result = row.getString(6) ?: unavailable("it has not ended")
                if (!row.getBoolean(5)) unavailable("it was not a dry one")
                Stored(
                    buildJsonObject {
                        put("kind", if (row.getString(3) == SingleRecipe.WORKFLOW) "recipe" else "workflow")
                        put("name", row.getString(2))
                        put("fingerprint", row.getString(4))
                    },
                    request(c, run),
                    answers(c, run),
                    json(result).let { all -> JsonObject(RESULT.filter { it in all }.associateWith(all::getValue)) },
                    row.getBoolean(7),
                )
            }.single()

    private fun request(
        c: Connection,
        run: UUID,
    ): JsonObject =
        c
            .query(
                "SELECT payload::text FROM automation.run_protocol WHERE run = ? AND section = 'request'",
                run,
            ) { asked(json(it.getString(1))) }
            .single()

    private fun answers(
        c: Connection,
        run: UUID,
    ): List<Answer> =
        c
            .query(
                "SELECT step_path, kind, write, effect, outcome, output::text FROM automation.effects " +
                    "WHERE run_id = ? AND kind IN ('${WorkflowStep.CALL}', '${WorkflowStep.DECIDE}') " +
                    "ORDER BY started_at, step_path",
                run,
            ) { row ->
                val path = row.getString(1)
                val ok = row.getString(5) == OUTCOME_OK
                val output = row.getString(6)?.let(::json)
                when {
                    row.getString(2) == WorkflowStep.DECIDE -> decision(c, run, path, ok)
                    row.getBoolean(3) -> if (row.getString(4) == SKIPPED) Answer.Skipped(path) else unanswered(path)
                    else -> if (ok && output != null) Answer.Set(path, output) else unanswered(path)
                }
            }

    /** Also of one that ended in a refusal: its rows are there, and the refusal is what the case expects. */
    private fun decision(
        c: Connection,
        run: UUID,
        path: String,
        ok: Boolean,
    ): Answer {
        val record = StepRecords.decision(c, run, path) ?: unanswered(path)
        // Without the answers the case would look whole and not be: what an LLM typed stands among the rows that were read.
        if ("llmCalls" in record) unavailable("the step $path asked an LLM, and a case does not have such answers yet")
        StepRecords.inputs(record)?.let { return Answer.Keyed(path, it) }
        StepRecords.staged(record)?.let { return Answer.Batch(path, it) }
        if (!ok && "inputs" !in record && DecideStep.INPUTS !in record) unanswered(path)
        throw RequestRefused(
            RequestErrorCode.INPUTS_NOT_KEPT,
            "the rows that the decision of the step $path was made from were not kept",
        )
    }

    private fun Text.answer(answer: Answer) =
        when (answer) {
            is Answer.Skipped -> add(NOBODY_KNOWS)
            is Answer.Set -> {
                val set = ArrowTables.decode(listOf(StagedSets.read(staging, answer.reference)))
                val names = set.columns.map { it.name }
                fields {
                    field("rows") { rows(names, set.rows.asSequence().map { it.map(Decisions::recorded) }) }
                }
            }
            is Answer.Keyed ->
                reads {
                    answer.inputs.forEach { (name, part) ->
                        val rows = part.jsonObject.getValue("rows").jsonArray
                        field(name) { rows(columns(part.jsonObject), rows.asSequence().map { it.jsonArray }) }
                    }
                }
            is Answer.Batch -> {
                val bytes = StagedSets.read(staging, answer.reference)
                reads {
                    BatchInputs.parts(
                        bytes,
                    ) { head, rows -> field(BatchInputs.name(head)) { rows(columns(head), rows) } }
                }
            }
        }

    private fun Text.reads(parts: Text.Fields.() -> Unit) = fields { field("reads") { fields(parts) } }

    private fun columns(part: JsonObject): List<String> = RecordedDecision.columns(part).map { it.name }

    /** Each row by the names of its columns. */
    private fun Text.rows(
        names: List<String>,
        rows: Sequence<List<JsonElement>>,
    ) {
        raw("[")
        rows.forEachIndexed { i, row ->
            if (i > 0) raw(",")
            add(JsonObject(names.zip(row).toMap()))
        }
        raw("]")
    }

    private fun unanswered(path: String): Nothing = unavailable("the step $path has no answer that a case could give")

    private fun unavailable(why: String): Nothing =
        throw RequestRefused(RequestErrorCode.CASE_NOT_AVAILABLE, "the run has no golden case: $why")

    /** A JSON text of at most [most] bytes, written piece by piece. One that gets longer is counted to its end, and dropped. */
    private class Text(
        private val most: Long,
    ) {
        private var text = StringBuilder()
        var bytes = 0L
            private set

        fun whole(): String? = text.toString().takeIf { bytes <= most }

        fun add(element: JsonElement) = add(JsonSize.of(element)) { element.toString() }

        /** Of ASCII alone. */
        fun raw(piece: String) = add(piece.length.toLong()) { piece }

        private fun add(
            size: Long,
            piece: () -> String,
        ) {
            bytes += size
            if (bytes <= most) text.append(piece()) else text = StringBuilder()
        }

        fun fields(write: Fields.() -> Unit) {
            raw("{")
            Fields().write()
            raw("}")
        }

        inner class Fields {
            private var first = true

            fun field(
                name: String,
                value: Text.() -> Unit,
            ) {
                if (!first) raw(",")
                first = false
                add(JsonPrimitive(name))
                raw(":")
                value()
            }
        }
    }

    internal companion object {
        private const val SKIPPED = "skipped"
        private val NOBODY_KNOWS = JsonObject(mapOf("outcome" to JsonNull))

        /** Who asked, and where the answer goes, whose address can hold a secret. */
        private val NOT_ASKED = setOf("client", "user", "callback")

        /** Of the run's result, what a case expects: the end and what was returned, the decisions and the effects. */
        private val RESULT = listOf("status", "returned", "decisions", "refused", "effects", "failure")

        /** What was asked in the request that the protocol [recorded] of a dry run. */
        fun asked(recorded: JsonObject): JsonObject =
            JsonObject(recorded - NOT_ASKED + ("dryRun" to JsonPrimitive(true)))

        private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    }
}
