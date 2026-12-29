// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.staging.StagingStore

/**
 * Where a workflow stands in its run: the run's own at the top, any other under the step that runs it. It says what the
 * names of the workflow's text mean there: whose request `request` is, and under which path its steps have their rows.
 */
class Place internal constructor(
    val piece: LoadedPiece,
    /** Where the sets are that the steps of the run answered. */
    internal val sets: StagingStore? = null,
    /** The step that runs this workflow; null for the run's own. */
    internal val caller: Caller? = null,
    /** In a round of a loop. */
    internal val inRound: Boolean = false,
) {
    internal class Caller(
        val place: Place,
        val step: WorkflowStep,
    )

    /** The path of a step of this workflow in the run; [step] is the one the manifest has. */
    internal fun at(step: String): String = caller?.let { "${it.place.at(checkNotNull(it.step.path))}/$step" } ?: step

    internal companion object {
        /** The place of the step at [path] in a run of the workflow [root]. */
        fun of(
            bundle: Bundle,
            root: String,
            path: String,
            sets: StagingStore?,
        ): Place =
            path.split('/').dropLast(1).fold(Place(bundle.pieces.getValue(root), sets)) { place, name ->
                val step = place.piece.steps.first { it.name == name && it.kind in WorkflowStep.CALLING }
                // A round is of the same workflow.
                val called = step.workflow?.let { bundle.pieces.getValue(it.name) } ?: return@fold place.round()
                Place(called, sets, Caller(place, step), place.inRound)
            }

        private fun Place.round() = Place(piece, sets, caller, inRound = true)
    }
}
