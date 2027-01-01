// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import org.tatrman.ttr.metadata.model.WorkflowDeployment

/**
 * An approval a run needs: of [kind], for the piece [name], on [fingerprint]. It is not [served] when a piece names
 * another one than the bundle has. Where a deployment names a piece that is not there, its [fingerprint] is empty.
 */
data class NeededApproval(
    val kind: String,
    val name: String,
    val fingerprint: String,
    val served: Boolean = true,
)

internal object NeededApprovals {
    /**
     * The kinds that are asked nowhere: a workflow's `values` cover its operations, an LLM call covers its lists. Every
     * other kind is asked, also one this service does not know: nobody can have approved it, so it is refused.
     */
    private val COVERED = setOf("operation", "closed_list", "template_list")

    /**
     * What must be approved for a run of [piece]: the piece, and everything reached from it through `uses`, to any depth.
     * A workflow and a recipe are asked on their text and on their values. Each is asked once.
     */
    fun of(
        piece: LoadedPiece,
        pieces: Map<String, LoadedPiece>,
    ): List<NeededApproval> {
        val asked = linkedSetOf<NeededApproval>()
        walk(piece, pieces, { asked += it }, {})
        return asked.toList()
    }

    /** What a run of [piece] uses and nobody is asked about by itself. */
    fun covered(
        piece: LoadedPiece,
        pieces: Map<String, LoadedPiece>,
    ): List<PieceUse> {
        val covered = linkedSetOf<PieceUse>()
        walk(piece, pieces, {}, { covered += it })
        return covered.toList()
    }

    private fun walk(
        piece: LoadedPiece,
        pieces: Map<String, LoadedPiece>,
        asked: (NeededApproval) -> Unit,
        covered: (PieceUse) -> Unit,
    ) {
        val reached = mutableSetOf<String>()

        fun walk(at: LoadedPiece) {
            if (!reached.add(at.name)) return
            val fingerprints = at.manifest.fingerprints
            asked(NeededApproval(at.manifest.kind, at.name, fingerprints.text))
            asked(NeededApproval("values", at.name, fingerprints.values))
            for (use in usesOf(at)) {
                when (use.kind) {
                    PieceManifest.WORKFLOW, PieceManifest.RECIPE -> {
                        val served =
                            pieces[use.name]?.takeIf {
                                it.manifest.kind == use.kind && it.manifest.fingerprints.text == use.fingerprint
                            }
                        if (served == null) {
                            asked(NeededApproval(use.kind, use.name, use.fingerprint, served = false))
                        } else {
                            walk(served)
                        }
                    }
                    in COVERED -> covered(use)
                    else -> asked(NeededApproval(use.kind, use.name, use.fingerprint))
                }
            }
        }
        walk(piece)
    }

    /** Everything that must be approved for a run of [deployment]: its workflow or recipe as in [of], and itself. */
    fun ofDeployment(
        deployment: WorkflowDeployment,
        bundle: Bundle,
    ): List<NeededApproval> = piecesOf(deployment, bundle) + itself(deployment, bundle)

    /** The approval of [deployment] itself. */
    fun itself(
        deployment: WorkflowDeployment,
        bundle: Bundle,
    ): NeededApproval =
        deployment.qname.name.let {
            NeededApproval(Approvables.DEPLOYMENT, it, bundle.deploymentFps.getValue(it))
        }

    /** Everything that some workflow or recipe of [bundle] needs, as it is there. */
    fun ofAll(bundle: Bundle): Set<NeededApproval> =
        bundle.pieces.values
            .filter { it.manifest.kind in setOf(PieceManifest.WORKFLOW, PieceManifest.RECIPE) }
            .flatMapTo(mutableSetOf()) { bundle.approvalsOf[it.name] ?: of(it, bundle.pieces) }

    /** [ofDeployment] without the deployment itself. */
    fun piecesOf(
        deployment: WorkflowDeployment,
        bundle: Bundle,
    ): List<NeededApproval> {
        val workflow = deployment.workflow
        val kind = if (workflow != null) PieceManifest.WORKFLOW else PieceManifest.RECIPE
        val name = workflow ?: deployment.recipe ?: return emptyList()
        val piece =
            bundle.pieces[name]?.takeIf { it.manifest.kind == kind }
                ?: return listOf(NeededApproval(kind, name, "", served = false))
        return bundle.approvalsOf[name] ?: of(piece, bundle.pieces)
    }

    const val LLM_CALL = "llm_call"

    /** What [piece] uses itself, and not through another one. */
    fun usesOf(piece: LoadedPiece): List<PieceUse> = piece.manifest.uses + piece.steps.flatMap(::named) + calls(piece)

    /** The LLM calls that a recipe makes, as its own list has them. */
    private fun calls(piece: LoadedPiece): List<PieceUse> =
        piece.recipe
            ?.recipe
            ?.llmCalls
            .orEmpty()
            .map { PieceUse(LLM_CALL, it.llmCall.name, it.llmCall.fingerprint) }

    /** What a step performs, should `uses` not name it. */
    private fun named(step: WorkflowStep): List<PieceUse> =
        listOfNotNull(
            step.recipe?.let { PieceUse(PieceManifest.RECIPE, it.name, it.fingerprint) },
            step.workflow?.let { PieceUse(PieceManifest.WORKFLOW, it.name, it.fingerprint) },
        )
}
