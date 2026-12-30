// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.CalledRows
import org.tatrman.automation.journal.OUTCOME_FAILED
import org.tatrman.automation.journal.query
import java.sql.Connection
import java.util.UUID

/** A loop over the rows of a set: how many rounds it has, what a round is given, and what the rounds came to. */
internal object Loops {
    /** The kind of a round's row in the journal. No step has it. */
    const val ROUND = "round"

    /** The step whose set the loop goes over. */
    private fun over(
        piece: LoadedPiece,
        loop: WorkflowStep,
    ): WorkflowStep? = piece.steps.firstOrNull { it.name == loop.over }

    /** Null when the loop can be carried out. Its steps are asked for themselves. */
    fun lacks(
        piece: LoadedPiece,
        loop: WorkflowStep,
    ): String? {
        val set = Reference(piece, loop.over.orEmpty())
        if (!set.ofSet) return "it goes over ${loop.over}, which the manifest does not declare as a set"
        return columns(piece, loop).map { Reference(piece, "${loop.item}.$it") }.firstOrNull { it.type == null }?.let {
            "it goes over ${loop.over}, whose column ${it.field} the manifest does not declare as a single value"
        }
    }

    /** The columns of a row, as the manifest declares them. */
    fun columns(
        piece: LoadedPiece,
        loop: WorkflowStep,
    ): Set<String> {
        val schema = over(piece, loop)?.out?.get("schema") as? JsonObject
        return (schema?.get("properties") as? JsonObject)?.keys.orEmpty()
    }

    /** The columns of a row that a step of the round names, also one of a loop inside it. */
    fun named(loop: WorkflowStep): Set<String> {
        fun of(steps: List<WorkflowStep>): List<String> =
            steps.flatMap { step ->
                step.input
                    .orEmpty()
                    .values
                    .map { it.ref } +
                    step.key?.values.orEmpty() +
                    step.value?.values.orEmpty() +
                    of(step.steps.orEmpty()) +
                    step.branches.orEmpty().flatMap { of(it.steps) }
            }
        val prefix = "${loop.item}."
        return of(loop.steps.orEmpty()).filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.toSet()
    }

    /**
     * The one place that says whether a loop may begin: null when it may. Its rows and the rounds that the run's other loops
     * have begun until now, [before], are together at most [most]. Those that a loop around it has still ahead are not
     * counted, so with a loop inside a loop a run can come to more. A loop without rows needs no round.
     */
    private fun refusal(
        over: String,
        rows: Int,
        before: Int,
        most: Int,
    ): String? {
        if (rows == 0 || rows.toLong() + before <= most) return null
        if (before == 0) return "$over has $rows rows, and a run may have $most rounds in its loops"
        return "$over has $rows rows; with the $before rounds that the run has had in its loops they are more " +
            "than the $most it may have"
    }

    private class Size(
        val rows: Int,
        val refusal: String?,
    )

    /**
     * The same each time it is asked in one loop. One that has had a round is not asked for the bound again: the run may be
     * in another process by then, with another setting.
     */
    private fun size(
        c: Connection,
        run: UUID,
        place: Place,
        loop: WorkflowStep,
        most: Int,
    ): Size {
        val over = loop.over.orEmpty()
        val set = RunValues.set(c, run, place, Reference(place.piece, over), over)
        val (before, own) =
            c
                .query(
                    "SELECT count(*), count(*) FILTER (WHERE starts_with(step_path, ?)) FROM automation.effects " +
                        "WHERE run_id = ? AND kind = '$ROUND'",
                    "${place.at(checkNotNull(loop.path))}[",
                    run,
                ) { it.getInt(1) to it.getInt(2) }
                .single()
        return Size(set.rows, if (own > 0) null else refusal(over, set.rows, before, most))
    }

    /**
     * How many rounds the engine is to begin. None for a loop that may not begin, or whose set cannot be read: the end of
     * the loop says it, for that one has an answer that can fail.
     */
    fun rounds(
        c: Connection,
        run: UUID,
        place: Place,
        loop: WorkflowStep,
        most: Int,
    ): Int =
        try {
            size(c, run, place, loop, most).let { if (it.refusal == null) it.rows else 0 }
        } catch (_: ValueException) {
            0
        }

    private class Ended(
        val number: Int,
        val outcome: String?,
        val error: String?,
        val code: FailureCode,
        val failedAt: String?,
    )

    /** What the loop at [place] came to: it has failed when each of its rounds has, and when it could not begin. */
    fun close(
        c: Connection,
        run: UUID,
        place: Place,
        loop: WorkflowStep,
        most: Int,
    ): StepAnswer {
        val rows =
            try {
                val size = size(c, run, place, loop, most)
                size.refusal?.let { return StepAnswer.Failed(it, FailureCode.OWN) }
                size.rows
            } catch (e: ValueException) {
                return StepAnswer.Failed(checkNotNull(e.message), e.code)
            }
        val rounds = ended(c, run, place.at(checkNotNull(loop.path)))
        if (rows > 0 && rounds.isEmpty()) {
            // It was refused by a setting that is another one now.
            val left = "more than the rounds that the run had left when the loop was to begin"
            return StepAnswer.Failed("${loop.over} has $rows rows, $left", FailureCode.OWN)
        }
        // Each round has written its end before the engine came here.
        check(rounds.size == rows && rounds.all { it.outcome != null }) {
            "the loop ${loop.name} has $rows rounds, and ${rounds.count { it.outcome != null }} have an end"
        }
        val failed = rounds.filter { it.outcome == OUTCOME_FAILED }
        val record =
            JsonObject(
                mapOf(
                    "rounds" to JsonPrimitive(rows),
                    "failed" to JsonArray(failed.map { JsonPrimitive(it.number) }),
                ),
            )
        if (rows == 0 || failed.size < rows) return StepAnswer.Done(record, record)
        val first = failed.first()
        val which = if (rows == 1) "the only round failed," else "each of the $rows rounds failed, the first one"
        val why = first.error?.let { ": ${FailureTexts.read(it, first.code)}" }.orEmpty()
        return StepAnswer.Failed("$which at ${first.failedAt}$why", FailureCode.OWN, record)
    }

    private fun ended(
        c: Connection,
        run: UUID,
        path: String,
    ): List<Ended> =
        c
            .query(
                "SELECT step_path, outcome, error, failure_code, effect_detail ->> '${CalledRows.FAILED_AT}' " +
                    "FROM automation.effects WHERE run_id = ? AND kind = '$ROUND' AND starts_with(step_path, ?) " +
                    // The rounds of the loops inside them are not its own.
                    "AND strpos(substr(step_path, length(?) + 1), '/') = 0",
                run,
                "$path[",
                path,
            ) {
                Ended(
                    checkNotNull(RoundPath.of(it.getString(1))).number,
                    it.getString(2),
                    it.getString(3),
                    FailureCode.stored(it.getString(4)),
                    it.getString(5),
                )
            }.sortedBy { it.number }
}

/** The path of a round, as `per_block[2]`: its loop, and its place in the loop's set. */
internal class RoundPath private constructor(
    val loop: String,
    val number: Int,
) {
    override fun toString() = "$loop[$number]"

    companion object {
        private val FORM = Regex("(.+)\\[(\\d+)]")

        fun of(path: String): RoundPath? =
            FORM.matchEntire(path)?.destructured?.let { (loop, number) -> RoundPath(loop, number.toInt()) }

        fun of(
            loop: String,
            number: Int,
        ) = RoundPath(loop, number)

        /** The rounds that [path] stands in, the outermost first, and not itself when it is one. */
        fun around(path: String): List<String> =
            path.indices.filter { path[it] == '/' && path[it - 1] == ']' }.map { path.substring(0, it) }
    }
}
