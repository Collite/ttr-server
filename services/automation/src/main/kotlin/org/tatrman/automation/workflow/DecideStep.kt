// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.RecipeDecision
import org.tatrman.automation.bundle.WorkflowStep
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
    /** The longest one evaluation may take. */
    private val timeout: Duration,
) {
    /** What is missing to carry out [step]; null when nothing is. */
    internal fun lacks(
        bundle: Bundle,
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String? {
        val name = step.recipe?.name
        val recipe = bundle.pieces[name]?.recipe?.recipe
        return when {
            step.given.orEmpty().isNotEmpty() -> "the recipe $name is given a set, and no step reads a set yet"
            // One that is not served has no approval either, and the refusal says so.
            recipe == null -> null
            recipe.llmCalls.isNotEmpty() -> "the recipe $name asks an LLM, and none can be asked yet"
            recipe.given.isNotEmpty() -> "the recipe $name is given a set, and no step reads a set yet"
            recipe.decision.ruleSets.isEmpty() ->
                "the recipe $name decides by a switch of its own, and only a rule set can be performed yet"
            recipe.decision.engine != RecipeDecision.DUCKDB ->
                "the recipe $name decides by the engine ${recipe.decision.engine}, which is not there"
            else -> ValuePerformers.unreadable(piece, step)
        }
    }

    internal fun perform(
        bundle: Bundle,
        piece: LoadedPiece,
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer {
        val named = checkNotNull(step.recipe) { "the step ${step.name} names no recipe" }
        val recipe = checkNotNull(bundle.pieces[named.name]?.recipe) { "no recipe ${named.name}" }
        return try {
            val c = EngineInternals.connection()
            val key = key(c, piece, step, call)
            val (asOf, rest) = times(c, call.run)
            if (key?.values?.any { it.value == null } == true) return nobody(named.name, key, null)
            val ask =
                DecisionAsk(
                    named.name,
                    named.fingerprint,
                    recipe,
                    RunScopes.read(c, call.run, bundle),
                    call.path,
                    bundle.modelFp,
                    key,
                    asOf,
                    minOf(timeout, rest),
                )
            answer(step, call, ask, decisions.decide(ask))
        } catch (e: ValueException) {
            StepAnswer.Failed(checkNotNull(e.message))
        } catch (e: NotDecided) {
            StepAnswer.Failed(checkNotNull(e.message), e.record)
        }
    }

    private fun answer(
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
                decided.record,
                REFUSED_CANDIDATE,
                verdicts,
            )
        }
        val set = step.out?.get("set").toString() == "true"
        if (!set) return StepAnswer.Done(value(step, verdicts), decided.record, verdicts)
        return try {
            val staged = StagedSets.stage(staging, step, call.run, call.attempt, decided.table)
            StepAnswer.Done(staged, decided.record, verdicts)
        } catch (e: StagingRefused) {
            val record =
                decided.record + (
                    e.cause
                        ?.message
                        ?.let { mapOf("cause" to Values.json(it)) }
                        .orEmpty()
                )
            StepAnswer.Failed(
                "the verdicts of the step ${step.path} cannot be staged: ${e.message}",
                JsonObject(record),
            )
        }
    }

    /** The one verdict, by the names the manifest declares. */
    private fun value(
        step: WorkflowStep,
        verdicts: Verdicts,
    ): JsonObject {
        val row =
            verdicts.rows.singleOrNull()
                ?: throw ValueException(
                    "the recipe ${verdicts.recipe} gave ${verdicts.rows.size} verdicts where one is meant",
                )
        val all =
            row.candidate + row.values + mapOf("route" to Values.json(row.route), "because" to Values.json(row.because))
        val declared = ((step.out?.get("schema") as? JsonObject)?.get("properties") as? JsonObject).orEmpty()
        return JsonObject(
            declared.keys.associateWith {
                all[it]
                    ?: throw ValueException("the recipe ${verdicts.recipe} answers no $it")
            },
        )
    }

    private fun nobody(
        recipe: String,
        key: Map<String, BoundValue>,
        record: JsonObject?,
    ) = StepAnswer.Failed(
        "the recipe $recipe has no candidate with ${key.entries.joinToString { (name, value) ->
            "$name = ${value.value}"
        }}",
        record,
        NO_CANDIDATE,
    )

    private fun key(
        c: Connection,
        piece: LoadedPiece,
        step: WorkflowStep,
        call: StepCall,
    ): Map<String, BoundValue>? {
        if (step.key.isNullOrEmpty()) return null
        // What "request" names inside a called workflow is not the request of the run.
        if ('/' in call.path) throw ValueException("a step of a called workflow cannot read values yet")
        val references = step.key.mapValues { (_, text) -> Reference(piece, text) }
        val values = RunValues.read(c, call.run, references.values)
        return references.mapValues { (_, reference) -> ValuePerformers.bound(reference, values.getValue(reference)) }
    }

    /** When the run started, and what is left of its time. */
    private fun times(
        c: Connection,
        run: UUID,
    ): Pair<Instant, Duration> =
        c
            .query(
                "SELECT started_at, floor(extract(epoch FROM deadline - clock_timestamp()) * 1000)::bigint " +
                    "FROM automation.runs WHERE id = ?",
                run,
            ) { it.getObject(1, OffsetDateTime::class.java).toInstant() to Duration.ofMillis(maxOf(1, it.getLong(2))) }
            .single()

    companion object {
        /** The kinds of a run's failure that a decision gives. */
        const val REFUSED_CANDIDATE = "refused_candidate"
        const val NO_CANDIDATE = "no_candidate"
    }
}
