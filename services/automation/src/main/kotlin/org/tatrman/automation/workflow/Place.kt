// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import org.tatrman.automation.bundle.Bundle
import org.tatrman.automation.bundle.LoadedPiece
import org.tatrman.automation.bundle.WorkflowStep
import org.tatrman.automation.staging.StagingStore

/**
 * Where a workflow stands in its run: the run's own at the top, any other under the step that runs it. It says what the
 * names of the workflow's text mean there: whose request `request` is, under which path its steps have their rows, and in
 * a round of a loop which row of the loop's set the item is.
 */
class Place internal constructor(
    val piece: LoadedPiece,
    /** Where the sets are that the steps of the run answered. */
    internal val sets: StagingStore? = null,
    /** The step that runs this workflow; null for the run's own. */
    internal val caller: Caller? = null,
    /** The round this is in; null outside every loop of this workflow. */
    internal val round: Round? = null,
) {
    internal class Caller(
        val place: Place,
        val step: WorkflowStep,
    )

    /** A round of the [loop] that stands at [outer], which may be in a round itself. It is of the same workflow. */
    internal class Round(
        val outer: Place,
        val loop: WorkflowStep,
        /** Its place in the loop's set, from 0. */
        val number: Int,
    )

    /**
     * The path in the run of a step of this workflow; [step] is the one the manifest has. A step outside the round's loop has
     * its row where the loop stands.
     */
    internal fun at(step: String): String {
        if (round != null) {
            val loop = checkNotNull(round.loop.path)
            return if (step.startsWith("$loop/")) {
                RoundPath.of(round.outer.at(loop), round.number).toString() + step.removePrefix(loop)
            } else {
                round.outer.at(step)
            }
        }
        return caller?.let { "${it.place.at(checkNotNull(it.step.path))}/$step" } ?: step
    }

    /** The round of the loop whose item is named [item]. */
    internal fun roundOf(item: String): Round? =
        generateSequence(round) { it.outer.round }.firstOrNull { it.loop.item == item }

    internal companion object {
        /** The place of the step at [path] in a run of the workflow [root]. */
        fun of(
            bundle: Bundle,
            root: String,
            path: String,
            sets: StagingStore?,
        ): Place =
            path.split('/').dropLast(1).fold(Place(bundle.pieces.getValue(root), sets)) { place, part ->
                val round = RoundPath.of(part) ?: return@fold place.inside(bundle, part)
                val loop = place.step(round.loop, WorkflowStep.FOR_EACH)
                Place(place.piece, sets, place.caller, Round(place, loop, round.number))
            }

        private fun Place.inside(
            bundle: Bundle,
            name: String,
        ): Place {
            val step = step(name, WorkflowStep.DO)
            return Place(bundle.pieces.getValue(checkNotNull(step.workflow).name), sets, Caller(this, step))
        }

        private fun Place.step(
            name: String,
            kind: String,
        ) = piece.steps.first { it.name == name && it.kind == kind }
    }
}
