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

/** Who carries out the steps of a [kind][WorkflowStep.kind]. */
fun interface Performers {
    fun of(kind: String): Performer
}

/** No kind of step can be carried out yet. */
object NotBuilt : Performers {
    override fun of(kind: String) =
        Performer { _, _ -> StepAnswer.Failed("a step of the kind $kind cannot be performed yet") }
}

/**
 * The workflows of the served bundle, and the steps of the bundle each run is pinned to. Without [performers] no run can be
 * asked for.
 */
class ServedWorkflows(
    private val bundles: Bundles,
    private val performers: Performers? = null,
) : Workflows {
    override fun all(): List<Workflow> = bundles.served?.workflows().orEmpty()

    override fun named(name: String): Workflow? = if (performers == null) null else super.named(name)

    override fun step(
        run: UUID,
        processKey: String,
        activity: String,
    ): Step? {
        // A name holds no `__`: what follows it is the binding's, for a second task of the same step.
        val step = pinned(run).stepAt(processKey, activity.substringBefore("__")) ?: return null
        val performer = (performers ?: NotBuilt).of(step.kind)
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
    ): WorkflowStep? = pieces.values.firstNotNullOfOrNull { it.processes[processKey] }?.get(activity)
}

/** What the engine is given of a bundle. */
fun Bundle.workflows(): List<Workflow> = pieces.values.mapNotNull { it.workflow(id) }

private fun LoadedPiece.workflow(bundle: String): Workflow? {
    val file = bpmn ?: return null
    val key = manifest.workflow?.bpmn?.processKey ?: return null
    return Workflow(name, key, file, bundle = bundle)
}
