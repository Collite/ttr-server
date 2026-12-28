// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.Bundles
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.journal.query
import java.util.UUID

/** Carries out one step. What it throws is no answer: the step is entered again. */
fun interface Performer {
    /** [piece] is the workflow the step belongs to. */
    fun perform(
        piece: LoadedPiece,
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer
}

/** Who carries out the steps of a workflow. */
interface Performers {
    /** These, for the workflows of [bundle]. */
    fun within(bundle: Bundle): Performers = this

    /** Whether a step of a [kind][WorkflowStep.kind] counts its sends itself. */
    fun counts(kind: String): Boolean = false

    /** For the steps of a [kind][WorkflowStep.kind]. */
    fun of(kind: String): Performer

    /**
     * What is missing to carry out this one step; null when nothing is. Asked before a run is started, also for a `do`
     * and for a `return` or `fail`. [piece] is the workflow it belongs to: what a step reads is said at another step.
     */
    fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ): String?
}

/** For the kinds that nothing carries out yet. */
object NotBuilt : Performers {
    override fun of(kind: String) = Performer { _, _, _ -> StepAnswer.Failed(notYet(kind), FailureCode.OWN) }

    override fun lacks(
        piece: LoadedPiece,
        step: WorkflowStep,
    ) = notYet(step.kind)

    private fun notYet(kind: String) = "a step of the kind $kind cannot be performed yet"
}

/** The workflows of the served bundle, and the steps of the bundle each run is pinned to. */
class ServedWorkflows(
    private val bundles: Bundles,
    private val performers: Performers,
) : Workflows {
    /** With the process of a single recipe, which is there before any bundle is. */
    override fun all(): List<Workflow> = listOf(SingleRecipe.workflow(null)) + bundles.served?.workflows().orEmpty()

    /** Nobody asks for it by its name: a recipe is asked for by its own. */
    override fun named(name: String): Workflow? = bundles.served?.workflows()?.firstOrNull { it.name == name }

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ): Step? {
        val bundle = pinned(run)
        val (piece, step) =
            (
                if (processKey ==
                    SingleRecipe.PROCESS
                ) {
                    recipe(run, bundle, activity)
                } else {
                    bundle.stepAt(processKey, activity)
                }
            )
                ?: return null
        val bound = performers.within(bundle)
        val performer = bound.of(step.kind)
        // The load refuses a call that does not say it; should one come here, it is not repeated.
        val write = step.writes ?: (step.kind == WorkflowStep.CALL)
        return Step(
            kind = step.kind,
            write = write,
            retryable = !write || step.retryable == true,
            operation = step.operation,
            counted = bound.counts(step.kind),
        ) { performer.perform(piece, step, it) }
    }

    override fun end(
        run: UUID,
        processKey: String,
        event: String,
    ): WorkflowEnd? {
        val pieces = pinned(run).pieces.values
        val (piece, end) =
            pieces.firstNotNullOfOrNull { piece -> piece.endAt(processKey, event)?.let { piece to it } } ?: return null
        if (end.kind != WorkflowStep.RETURN) return WorkflowEnd.Fail(end.message.orEmpty())
        return WorkflowEnd.Return { c -> Returns.of(c, run, piece, end) }
    }

    override fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ): String? =
        pinned(run)
            .stepAt(processKey, activity)
            ?.second
            ?.workflow
            ?.processKey

    /** The one step of a run of a single recipe; the run's row says which recipe, and whether it has a key. */
    private fun recipe(
        run: UUID,
        bundle: Bundle,
        activity: String,
    ): Pair<LoadedPiece, WorkflowStep>? {
        val (name, keyed) =
            EngineInternals
                .connection()
                .query("SELECT recipe, key <> '{}'::jsonb FROM automation.runs WHERE id = ?", run) {
                    it.getString(1) to it.getBoolean(2)
                }.single()
        val recipe = checkNotNull(bundle.pieces[name]) { "the bundle ${bundle.id} has no recipe $name" }
        val piece = SingleRecipe.of(recipe, keyed)
        return piece.stepAt(SingleRecipe.PROCESS, activity)?.let { piece to it }
    }

    /** Read on the engine's connection: the run's row may not have been committed yet. */
    private fun pinned(run: UUID): Bundle {
        val id =
            EngineInternals
                .connection()
                .query("SELECT bundle_id FROM automation.runs WHERE id = ?", run) { it.getString(1) }
                .singleOrNull()
        checkNotNull(id) { "the run $run is pinned to no bundle" }
        return checkNotNull(bundles.bundle(id)) { "the bundle $id has no stored files" }
    }

    private fun Bundle.stepAt(
        processKey: String,
        activity: String,
    ): Pair<LoadedPiece, WorkflowStep>? =
        pieces.values.firstNotNullOfOrNull { piece -> piece.stepAt(processKey, activity)?.let { piece to it } }
}

/** What the engine is given of a bundle. */
fun Bundle.workflows(): List<Workflow> = pieces.values.mapNotNull { it.workflow(id) }

/** Null for a piece that is no workflow. */
internal fun LoadedPiece.workflow(bundle: String): Workflow? {
    val file = bpmn ?: return null
    val key = manifest.workflow?.bpmn?.processKey ?: return null
    return Workflow(name, key, file, bundle = bundle)
}
