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
    fun perform(
        step: WorkflowStep,
        call: StepCall,
    ): StepAnswer
}

/** Who carries out the steps of a workflow. */
interface Performers {
    /** For the steps of a [kind][WorkflowStep.kind]. */
    fun of(kind: String): Performer

    /**
     * What is missing to carry out this one step; null when nothing is. Asked before a run is started, also for a `do`
     * and for a `return` or `fail`.
     */
    fun lacks(step: WorkflowStep): String?
}

/** No kind of step can be carried out yet. */
object NotBuilt : Performers {
    override fun of(kind: String) = Performer { _, _ -> StepAnswer.Failed(notYet(kind)) }

    override fun lacks(step: WorkflowStep) = notYet(step.kind)

    private fun notYet(kind: String) = "a step of the kind $kind cannot be performed yet"
}

/** The workflows of the served bundle, and the steps of the bundle each run is pinned to. */
class ServedWorkflows(
    private val bundles: Bundles,
    private val performers: Performers = NotBuilt,
) : Workflows {
    override fun all(): List<Workflow> = bundles.served?.workflows().orEmpty()

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ): Step? {
        val step = pinned(run).stepAt(processKey, activity) ?: return null
        val performer = performers.of(step.kind)
        // The load refuses a call that does not say it; should one come here, it is not repeated.
        val write = step.writes ?: (step.kind == WorkflowStep.CALL)
        return Step(
            kind = step.kind,
            write = write,
            retryable = !write || step.retryable == true,
            operation = step.operation,
        ) { performer.perform(step, it) }
    }

    override fun called(
        run: UUID,
        processKey: String,
        activity: String,
    ): String? = pinned(run).stepAt(processKey, activity)?.workflow?.processKey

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
    ): WorkflowStep? = pieces.values.firstNotNullOfOrNull { it.stepAt(processKey, activity) }
}

/** What the engine is given of a bundle. */
fun Bundle.workflows(): List<Workflow> = pieces.values.mapNotNull { it.workflow(id) }

/** Null for a piece that is no workflow. */
internal fun LoadedPiece.workflow(bundle: String): Workflow? {
    val file = bpmn ?: return null
    val key = manifest.workflow?.bpmn?.processKey ?: return null
    return Workflow(name, key, file, bundle = bundle)
}
