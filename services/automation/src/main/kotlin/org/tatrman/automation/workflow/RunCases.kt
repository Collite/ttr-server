// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.Cause
import org.tatrman.automation.journal.Journal
import org.tatrman.automation.journal.OUTCOME_FAILED
import org.tatrman.automation.journal.OUTCOME_OK
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.ENGINE_RUN_KINDS
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import org.tatrman.automation.protocol.whileProtocolIsThere
import org.tatrman.automation.runner.ArrowTables
import org.tatrman.automation.staging.StagingStore
import java.sql.Connection
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import javax.sql.DataSource

/**
 * A dry run as a golden case: the piece, the request, when it was, for each step that read something the rows it was given,
 * and what came of it. Everything is what the run itself has kept; nothing is read again. The rows are loaded one step after
 * the other.
 */
class RunCases(
    private val db: DataSource,
    private val staging: StagingStore,
    /** The size of the largest case, as text. */
    private val maxBytes: Long,
    private val rows: KeptRows,
) {
    /** Whether [run] is a trial that [client] asked for and whose preview is [person]'s. */
    fun isTrialOf(
        run: UUID,
        client: String,
        person: PreviewPerson,
    ) = db.isTrialOf(run, client, person)

    /** The case as JSON, null when there is no such run of the engine. Whether the caller may read it is asked before this. */
    fun of(run: UUID): String? = db.whileProtocolIsThere(run) { rows.alone { room -> case(run, room) } }

    private fun case(
        run: UUID,
        room: KeptRows.Room,
    ): String? {
        val stored = db.readCommitted { c -> stored(c, run) } ?: return null
        if (stored.released && stored.answers.any { it is Answer.Set || it is Answer.Batch }) {
            throw StagedSets.released()
        }
        room.over(stored.answers.sumOf { it.bytes }, "the golden case of the run $run")
        val text = Text(maxBytes)
        text.fields {
            field("piece") { add(stored.piece) }
            field("request") { add(stored.request) }
            field("asOf") { add(JsonPrimitive(stored.at.toString())) }
            field("responses") { fields { stored.answers.forEach { field(it.path) { answer(run, it) } } } }
            field("result") { add(stored.result) }
        }
        return text.whole() ?: unavailable("its case has ${text.bytes} bytes, and at most $maxBytes are given")
    }

    /** What one step was answered. */
    private sealed interface Answer {
        val path: String

        /** What its rows take where they are kept. */
        val bytes: Long get() = 0

        /** Whether a write before it was skipped: what it read may not be what it would have been. */
        val afterSkippedWrite: Boolean get() = false

        /** A write that was skipped: nobody knows what would have become of it. */
        class Skipped(
            override val path: String,
        ) : Answer

        /** The set that a call read. */
        class Set(
            override val path: String,
            val reference: JsonObject,
            override val afterSkippedWrite: Boolean,
        ) : Answer {
            override val bytes = StepRecords.bytes(reference)
        }

        /** What an LLM answered a step that asked about one text: a value for each column. */
        class Record(
            override val path: String,
            val values: JsonObject,
            override val afterSkippedWrite: Boolean,
        ) : Answer

        /** The rows of a decision by a key, which are in its entry of the protocol. */
        class Keyed(
            override val path: String,
            val seq: Long,
            /** The relations among them that an LLM answered. */
            val typed: kotlin.collections.Set<String>,
            override val bytes: Long,
            override val afterSkippedWrite: Boolean,
            /** The parts that are the set of another step. The case has them there, and not twice. */
            val given: kotlin.collections.Set<String>,
        ) : Answer

        /** The rows of a decision about every candidate; [given] as of [Keyed]. */
        class Batch(
            override val path: String,
            val reference: JsonObject,
            val typed: kotlin.collections.Set<String>,
            override val afterSkippedWrite: Boolean,
            val given: kotlin.collections.Set<String>,
        ) : Answer {
            override val bytes = StepRecords.bytes(reference)
        }
    }

    private class Stored(
        val piece: JsonObject,
        val request: JsonObject,
        /** When the run started, which its decisions had as the time. */
        val at: Instant,
        val answers: List<Answer>,
        val result: JsonObject,
        val released: Boolean,
    )

    private fun stored(
        c: Connection,
        run: UUID,
    ): Stored? =
        c
            .query(
                "SELECT kind, recipe, workflow, workflow_fp, dry_run, result::text, staging_released_at IS NOT NULL, " +
                    "started_at FROM automation.runs " +
                    "WHERE id = ? AND kind IN (${ENGINE_RUN_KINDS.joinToString { "'$it'" }})",
                run,
            ) { row ->
                if (row.getString(1) != RUN_KIND_WORKFLOW) unavailable("it is a direct call")
                val result = row.getString(6)?.let(::json) ?: unavailable("it has not ended")
                if (!row.getBoolean(5)) unavailable("it was not a dry one")
                decided(result)
                roundsDecided(c, run)
                Stored(
                    buildJsonObject {
                        put("kind", if (row.getString(3) == SingleRecipe.WORKFLOW) "recipe" else "workflow")
                        put("name", row.getString(2))
                        put("fingerprint", row.getString(4))
                    },
                    request(c, run),
                    row.getObject(8, OffsetDateTime::class.java).toInstant(),
                    answers(c, run),
                    JsonObject(RESULT.filter { it in result }.associateWith(result::getValue) + rounds(result)),
                    row.getBoolean(7),
                )
            }.singleOrNull()

    /**
     * A case holds what the piece decides. So a run that failed has one only when the piece itself says so ([DECIDED]), and
     * not when somebody, the clock, a store, the memory or whatever else ended it.
     */
    private fun decided(result: JsonObject) {
        val failure = result["failure"] as? JsonObject ?: return
        when ((failure["kind"] as? JsonPrimitive)?.contentOrNull) {
            in DECIDED -> return
            Cause.CANCEL.kind -> unavailable("it was cancelled")
            Cause.DEADLINE.kind -> unavailable("it ran out of its time")
            Cause.PAUSE.kind -> unavailable("the pause of the service ended it")
            else -> {
                val step = (failure["step"] as? JsonPrimitive)?.contentOrNull
                val what = if (step == null) "it failed" else "the step $step failed"
                unavailable("$what, and that is not what the piece decides")
            }
        }
    }

    private class Round(
        val path: String,
        val failed: Boolean,
        /** Of its failure, null when that has none but `step`. */
        val kind: String?,
        val at: String,
    )

    /**
     * The same of the rounds, whose failures are not the run's. One that failed because each round of a loop inside it did
     * is judged by those.
     */
    private fun roundsDecided(
        c: Connection,
        run: UUID,
    ) {
        val rounds =
            c.query(
                "SELECT step_path, outcome, failure_kind, " +
                    "coalesce(effect_detail ->> '${CalledRows.FAILED_AT}', step_path) " +
                    "FROM automation.effects WHERE run_id = ? AND kind = '${Loops.ROUND}' " +
                    "ORDER BY started_at, step_path",
                run,
            ) { Round(it.getString(1), it.getString(2) == OUTCOME_FAILED, it.getString(3), it.getString(4)) }
        // The loops of which each round failed.
        val lost =
            rounds
                .groupBy { checkNotNull(RoundPath.of(it.path)).loop }
                .filterValues { of -> of.all { it.failed } }
                .keys
        rounds.firstOrNull { it.failed && it.kind !in DECIDED && it.at !in lost }?.let {
            unavailable("the round ${it.path} failed at ${it.at}, and that is not what the piece decides")
        }
    }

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
    ): List<Answer> {
        val after = StepRecords.afterSkippedWrite(c, run)
        val askedLlm = StepRecords.askedLlm(c, run)
        return c
            .query(
                "SELECT step_path, kind, write, effect, outcome, output::text FROM automation.effects " +
                    "WHERE run_id = ? AND kind IN ('${WorkflowStep.CALL}', '${WorkflowStep.DECIDE}') " +
                    // Nothing answers it: that the run ended there, and with which values, is in the result.
                    "AND state <> '${Journal.NEEDS_APPROVAL}' " +
                    "ORDER BY started_at, step_path",
                run,
            ) { row ->
                val path = row.getString(1)
                val ok = row.getString(5) == OUTCOME_OK
                val output = row.getString(6)?.let(::json)
                when {
                    row.getString(2) == WorkflowStep.DECIDE -> decision(c, run, path, ok, path in after)
                    row.getBoolean(3) -> if (row.getString(4) == SKIPPED) Answer.Skipped(path) else unanswered(path)
                    !ok || output == null -> unanswered(path)
                    path in askedLlm && !StagedSets.isReference(output) -> Answer.Record(path, output, path in after)
                    else -> Answer.Set(path, output, path in after)
                }
            }
    }

    /** Also of one that ended in a refusal: its rows are there, and the refusal is what the case expects. */
    private fun decision(
        c: Connection,
        run: UUID,
        path: String,
        ok: Boolean,
        after: Boolean,
    ): Answer {
        val decision = StepRecords.decision(c, run, path) ?: unanswered(path)
        val typed = decision.typed.orEmpty()
        // Without the names what an LLM answered would stand among the rows that were read, as if a database had them.
        val told = decision.typed?.isEmpty() != true
        if (told) decision.inputBytes?.let { return Answer.Keyed(path, decision.seq, typed, it, after, decision.given) }
        if (told) decision.staged?.let { return Answer.Batch(path, it, typed, after, decision.given) }
        if (!ok && !decision.hadInputs) unanswered(path)
        throw RequestRefused(
            RequestErrorCode.INPUTS_NOT_KEPT,
            "the rows that the decision of the step $path was made from were not kept",
        )
    }

    private fun Text.answer(
        run: UUID,
        answer: Answer,
    ) = when (answer) {
        is Answer.Skipped -> add(NOBODY_KNOWS)
        is Answer.Set -> {
            val set = ArrowTables.decode(listOf(StagedSets.read(staging, answer.reference)))
            val names = set.columns.map { it.name }
            fields {
                field("rows") { rows(names, set.rows.asSequence().map { it.map(Decisions::recorded) }) }
                after(answer)
            }
        }
        is Answer.Record ->
            fields {
                field("rows") { rows(answer.values.keys.toList(), sequenceOf(answer.values.values.toList())) }
                after(answer)
            }
        is Answer.Keyed -> {
            val inputs =
                db.readCommitted { c -> StepRecords.inputs(c, run, answer.seq) } ?: throw StagedSets.released()
            reads(answer, answer.typed) { give ->
                (inputs - answer.given).forEach { (name, part) ->
                    val rows = part.jsonObject.getValue("rows").jsonArray
                    give(name, columns(part.jsonObject), rows.asSequence().map { it.jsonArray })
                }
            }
        }
        is Answer.Batch -> {
            val bytes = StagedSets.read(staging, answer.reference)
            reads(answer, answer.typed) { give ->
                BatchInputs.parts(bytes) { head, rows ->
                    val name = BatchInputs.name(head)
                    // Its rows are to be read to the end, also when nobody wants them.
                    if (name in answer.given) rows.forEach { _ -> } else give(name, columns(head), rows)
                }
            }
        }
    }

    /** What was read, and apart from it the relations [typed] that an LLM answered. [parts] gives them all, each time. */
    private fun Text.reads(
        answer: Answer,
        typed: Set<String>,
        parts: ((String, List<String>, Sequence<List<JsonElement>>) -> Unit) -> Unit,
    ) = fields {
        field("reads") {
            fields {
                parts { name, columns, rows ->
                    // Whoever gives the rows reads on behind them.
                    if (name in typed) rows.count() else field(name) { rows(columns, rows) }
                }
            }
        }
        if (typed.isNotEmpty()) {
            field("answers") {
                fields {
                    parts { name, columns, rows ->
                        if (name in
                            typed
                        ) {
                            field(name) { fields { field("rows") { rows(columns, rows) } } }
                        } else {
                            rows.count()
                        }
                    }
                }
            }
        }
        after(answer)
    }

    /** As the protocol has it: only where it is so. */
    private fun Text.Fields.after(answer: Answer) {
        if (answer.afterSkippedWrite) field("afterSkippedWrite") { raw("true") }
    }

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

        /** The kinds of a failure that are the piece's own word: its `fail`, and what a decision says of its candidates. */
        private val DECIDED = setOf(Sealing.FAIL, DecideStep.REFUSED_CANDIDATE, DecideStep.NO_CANDIDATE)

        /** Who asked, and where the answer goes, whose address can hold a secret. */
        private val NOT_ASKED = setOf("client", "user", "callback")

        /** Of the run's result, what a case expects: the end and what was returned, the decisions and the effects. */
        private val RESULT = listOf("status", "returned", "decisions", "refused", "effects", "failure")

        /** Only of a run that had some: the case of a workflow without a loop says nothing of rounds. */
        private fun rounds(result: JsonObject): Map<String, JsonElement> =
            result.filter { (name, value) -> name == "rounds" && value is JsonArray && value.isNotEmpty() }

        /** What was asked in the request that the protocol [recorded] of a dry run. */
        fun asked(recorded: JsonObject): JsonObject =
            JsonObject(recorded - NOT_ASKED + ("dryRun" to JsonPrimitive(true)))

        private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    }
}
