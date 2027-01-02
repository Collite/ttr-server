// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.ttr.metadata.model.WorkflowDeployment

/**
 * The routes that the `review` of a deployment names have to be routes that its workflow or its recipe can decide: of
 * any other one no decision is ever drawn, and whoever approves the deployment would approve a share of nothing.
 */
internal object ReviewedRoutes {
    /** What is wrong with the routes of [deployment], where [pieces] are those of the commit. */
    fun problems(
        deployment: WorkflowDeployment,
        pieces: Map<String, LoadedPiece>,
    ): List<String> {
        val kind = if (deployment.workflow != null) PieceManifest.WORKFLOW else PieceManifest.RECIPE
        val piece = pieces[deployment.workflow ?: deployment.recipe]?.takeIf { it.manifest.kind == kind }
        val decided = piece?.let { routes(it, pieces) } ?: return emptyList()
        val why =
            if (decided.isEmpty()) {
                "the $kind ${piece.name} decides nothing"
            } else {
                "the $kind ${piece.name} does not decide it, only ${decided.sorted().joinToString()}"
            }
        return deployment.review.keys
            .filter { it !in decided }
            .map { "deployment ${deployment.qname.name}: its review of the route $it: $why" }
    }

    /**
     * The routes of the recipe [piece], or of every recipe that the workflow [piece] and those that it runs ask. Null when
     * one of these is not in the commit: what it decides is not known, and that it is not there is told elsewhere.
     */
    private fun routes(
        piece: LoadedPiece,
        pieces: Map<String, LoadedPiece>,
    ): Set<String>? {
        val reached = NeededApprovals.of(piece, pieces)
        if (reached.any { !it.served }) return null
        return reached
            .filter { it.kind == PieceManifest.RECIPE }
            .map { pieces[it.name]?.recipe?.recipe ?: return null }
            .flatMapTo(mutableSetOf()) { recipe -> recipe.roles.routes.map { it.name } }
    }
}
