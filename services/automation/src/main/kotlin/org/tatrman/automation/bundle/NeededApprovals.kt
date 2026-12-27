// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

/**
 * An approval a run needs: of [kind], for the piece [name], on [fingerprint]. It is not [served] when a piece names
 * another one than the bundle has; then no approval helps.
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
            for (use in at.manifest.uses + at.steps.flatMap(::named)) {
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

    /** What a step performs, should `uses` not name it. */
    private fun named(step: WorkflowStep): List<PieceUse> =
        listOfNotNull(
            step.recipe?.let { PieceUse(PieceManifest.RECIPE, it.name, it.fingerprint) },
            step.workflow?.let { PieceUse(PieceManifest.WORKFLOW, it.name, it.fingerprint) },
        )
}
