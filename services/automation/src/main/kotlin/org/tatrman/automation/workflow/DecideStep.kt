// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.RecipeDecision
import org.tatrman.automation.bundle.RecipePiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.VerdictTable
import org.tatrman.automation.journal.VerdictWrite
import org.tatrman.automation.journal.query
import org.tatrman.automation.runner.BoundValue
import org.tatrman.automation.staging.StagingRefused
import org.tatrman.automation.staging.StagingStore
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Carries out a `decide`: the recipe of the bundle the run is pinned to, for one candidate or for all it finds. A step
 * entered again decides anew, at the same instant: the run's start.
 */
class DecideStep(
    private val decisions: Decisions,
    private val staging: StagingStore,
    /** The longest one evaluation may take, with what it writes. */
    private val timeout: Duration,
    /** Where the verdicts go; null when the ledger keeps them itself. */
    private val table: VerdictTable? = null,
) {
    /** What is missing to carry out [step]; null when nothing is. */
    internal fun lacks(
        bundle: Bundle,
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        val name = step.recipe?.name
        val recipe = bundle.pieces[name]?.recipe?.recipe
        val given = step.given.orEmpty()
        val missing =
            recipe
                ?.given
                .orEmpty()
                .map { it.name }
                .firstOrNull { it !in given }
        return when {
            // One that is not served has no approval either, and the refusal says so.
            recipe == null -> null
            recipe.llmCalls.isNotEmpty() && !decisions.asksLlm ->
                "the recipe $name asks an LLM, and no LLM gateway is set up"
            recipe.llmCalls.any { !it.readable } ->
                "the recipe $name asks an LLM for an answer of a form that is not known here"
            recipe.asksOfGiven.isNotEmpty() ->
                "the recipe $name asks an LLM about the rows of a set that it is given, and no step can do that yet"
            missing != null -> notGiven(name, piece, missing)
            given.any { (_, from) -> Reference(piece, from).let { it.path == null || !it.ofSet } } ->
                "the recipe $name is given what the manifest does not declare as a set"
            recipe.decision.ruleSets.isEmpty() ->
                "the recipe $name decides by a switch of its own, and only a rule set can be performed yet"
            recipe.decision.engine != RecipeDecision.DUCKDB ->
                "the recipe $name decides by the engine ${recipe.decision.engine}, which is not there"
            bundle.pieces[name]
                ?.recipe
                ?.decision
                ?.candidates == null ->
                "the recipe $name does not say how its candidates are found in a way that can be performed"
            table != null && !VerdictTable.fits(recipe) ->
                "the recipe $name has a verdict table without a place for each step's rows: build it with a newer compiler"
            else -> ValuePerformers.unreadable(piece, step)
        }
    }

    private fun notGiven(
        recipe: String?,
        piece: LoadedPiece,
        set: String,
    ) = if (SingleRecipe.runs(piece)) {
        "the recipe $recipe decides over the set $set, which only a step of a workflow can give it"
    } else {
        "the recipe $recipe decides over the set $set, and the step does not give it"
    }

    internal fun perform(
        bundle: Bundle,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer {
        val named = checkNotNull(step.recipe) { "the step ${step.name} names no recipe" }
        val recipe = checkNotNull(bundle.pieces[named.name]?.recipe) { "no recipe ${named.name}" }
        val begun = System.nanoTime()
        return try {
            val c = EngineInternals.connection()
            val run = started(c, call.run)
            val time = minOf(timeout, run.rest)
            val scope = RunScopes.read(c, call.run, bundle)
            val (answer, inputs) = decided(c, bundle, place, step, call, run.at, time, scope)

            fun rest() = time.minusNanos(System.nanoTime() - begun)
            val ended = tabled(bundle, recipe, named.name, call, run, scope, answer, ::rest)
            if (inputs == null) return ended
            // Last, and for half of the time that is left: a slow store takes none from what the step is for.
            val within = rest().dividedBy(2).coerceAtLeast(Duration.ofMillis(1))
            val ref = "runs/${call.run}/steps/${call.path}.${call.attempt}.inputs.jsonl"
            ended.saying(INPUTS, inputs.stage(staging, ref, within))
        } catch (e: ValueException) {
            StepAnswer.Failed(checkNotNull(e.message), e.code)
        }
    }

    /** [answer] once its rows are in the model's verdict table, which has their values then and the ledger has not. */
    private fun tabled(
        bundle: Bundle,
        recipe: RecipePiece,
        name: String,
        call: StepCall,
        run: Started,
        scope: CallScope,
        answer: StepAnswer,
        rest: () -> Duration,
    ): StepAnswer {
        if (table == null) return answer
        // A dry run's decisions are in its result and its protocol; the model's table has what real runs decided.
        if (run.dry) return answer.kept()
        val rows = answer.verdicts()?.rows.orEmpty()
        // Only an entry before this one can have left rows.
        if (rows.isEmpty() && call.attempt == 1) return answer.kept()
        val write =
            VerdictWrite(
                bundle,
                name,
                recipe.recipe,
                bundle.pieces
                    .getValue(name)
                    .manifest.fingerprints.values,
                scope,
                call.path,
                call.attempt,
                run.at,
                rows,
            )
        val kept = table.replace(write, rest())
        val said = JsonObject(answer.evaluation.orEmpty() + (KEPT to kept.record))
        // What failed the decision is what the caller is told; that its rows were not written stands beside it.
        if (kept.failure == null || answer is StepAnswer.Failed) return answer.kept(said)
        return kept.failure.copy(evaluation = said)
    }

    /** What the decision came to, and the rows it was made from where its record has none. */
    private data class Outcome(
        val answer: StepAnswer,
        val inputs: BatchInputs? = null,
    )

    private fun decided(
        c: Connection,
        bundle: Bundle,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        asOf: Instant,
        time: Duration,
        scope: CallScope,
    ): Outcome {
        val named = checkNotNull(step.recipe)
        return try {
            val key = key(c, place, step, call)
            if (key?.values?.any { it.value == null } == true) return Outcome(nobody(named.name, key, null))
            val ask =
                DecisionAsk(
                    named.name,
                    named.fingerprint,
                    checkNotNull(bundle.pieces.getValue(named.name).recipe),
                    scope,
                    call.path,
                    bundle.modelFp,
                    key,
                    asOf,
                    time,
                    given(c, place, step, call),
                )
            val decided = decisions.decide(ask, call.large, call.sized)
            Outcome(answer(place, step, call, ask, decided), decided.inputs)
        } catch (e: ValueException) {
            Outcome(StepAnswer.Failed(checkNotNull(e.message), e.code))
        } catch (e: NotDecided) {
            Outcome(StepAnswer.Failed(checkNotNull(e.message), e.code, e.record))
        }
    }

    private fun StepAnswer.verdicts(): Verdicts? =
        when (this) {
            is StepAnswer.Done -> verdicts
            is StepAnswer.Failed -> verdicts
            else -> null
        }

    /** The same answer, whose rows the ledger keeps without their values. */
    private fun StepAnswer.kept(said: JsonObject? = evaluation): StepAnswer =
        when (this) {
            is StepAnswer.Done -> copy(evaluation = said, verdicts = verdicts?.copy(withValues = false))
            is StepAnswer.Failed -> copy(evaluation = said, verdicts = verdicts?.copy(withValues = false))
            else -> this
        }

    /** The same answer, whose entry in the protocol also has [what]. */
    private fun StepAnswer.saying(
        name: String,
        what: JsonObject,
    ): StepAnswer {
        val said = JsonObject(evaluation.orEmpty() + (name to what))
        return when (this) {
            is StepAnswer.Done -> copy(evaluation = said)
            is StepAnswer.Failed -> copy(evaluation = said)
            else -> this
        }
    }

    private fun answer(
        place: Place,
        step: WorkflowStep,
        call: StepCall,
        ask: DecisionAsk,
        decided: Decided,
    ): StepAnswer {
        val verdicts = decided.verdicts
        if (ask.key != null && !decided.found) return nobody(ask.name, ask.key, decided.record)
        if (verdicts.allRefused) {
            return StepAnswer.Failed(
                "the recipe ${ask.name} refused every candidate: ${verdicts.reasons}",
                FailureCode.OWN,
                decided.record,
                REFUSED_CANDIDATE,
                verdicts,
            )
        }
        // Nobody reads a set of a recipe that was asked for by itself, so none is staged, however many verdicts there are.
        if (SingleRecipe.runs(place.piece)) return StepAnswer.Done(null, decided.record, verdicts)
        val set = step.out?.get("set").toString() == "true"
        if (!set) return StepAnswer.Done(verdicts.only(declared(step)), decided.record, verdicts)
        return try {
            val staged = StagedSets.stage(staging, step, call.run, call.path, call.attempt, decided.table)
            StepAnswer.Done(staged, decided.record, verdicts)
        } catch (e: StagingRefused) {
            StepAnswer.Failed(
                "the verdicts of the step ${call.path} cannot be staged: ${e.whole}",
                if (e.tooLarge) FailureCode.OWN else FailureCode.of(FailureTexts.STAGING_FAILED),
                decided.record,
            )
        }
    }

    /** The names the manifest declares for what the step gives. */
    private fun declared(step: WorkflowStep): Set<String> =
        ((step.out?.get("schema") as? JsonObject)?.get("properties") as? JsonObject)?.keys.orEmpty()

    private fun nobody(
        recipe: String,
        key: Map<String, BoundValue>,
        record: JsonObject?,
    ) = StepAnswer.Failed(
        "the recipe $recipe has no candidate with ${key.entries.joinToString { (name, value) ->
            "$name = ${value.value}"
        }}",
        FailureCode.OWN,
        record,
        NO_CANDIDATE,
    )

    private fun key(
        c: Connection,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
    ): Map<String, BoundValue>? {
        if (step.key.isNullOrEmpty()) return null
        val references = step.key.mapValues { (_, text) -> Reference(place.piece, text) }
        val values = RunValues.read(c, call.run, place, references.values)
        return references.mapValues { (_, reference) -> ValuePerformers.bound(reference, values.getValue(reference)) }
    }

    /** The sets that earlier steps answered, by the recipe's names for them. The decision itself reads their rows. */
    private fun given(
        c: Connection,
        place: Place,
        step: WorkflowStep,
        call: StepCall,
    ): Map<String, GivenSet> =
        step.given.orEmpty().mapValues { (_, from) ->
            val named = "the set $from"
            val set = RunValues.set(c, call.run, place, Reference(place.piece, from), named)
            GivenSet(set.path, set.rows) { held -> StagedSets.whole(staging, set, named, held) }
        }

    /** When the run started, what is left of its time, and whether it is a dry one. */
    private class Started(
        val at: Instant,
        val rest: Duration,
        val dry: Boolean,
    )

    private fun started(
        c: Connection,
        run: UUID,
    ): Started =
        c
            .query(
                // A golden case says the time that its rules read.
                "SELECT coalesce(as_of, started_at), " +
                    "floor(extract(epoch FROM deadline - clock_timestamp()) * 1000)::bigint, dry_run " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) {
                Started(
                    it.getObject(1, OffsetDateTime::class.java).toInstant(),
                    Duration.ofMillis(maxOf(1, it.getLong(2))),
                    it.getBoolean(3),
                )
            }.single()

    companion object {
        /** The kinds of a run's failure that a decision gives. */
        const val REFUSED_CANDIDATE = "refused_candidate"
        const val NO_CANDIDATE = "no_candidate"

        /** What the protocol says of the rows in the verdict table. */
        private const val KEPT = "verdictTable"

        /** What it says of the rows a decision without a key was made from. */
        internal const val INPUTS = "inputsRef"
    }
}
