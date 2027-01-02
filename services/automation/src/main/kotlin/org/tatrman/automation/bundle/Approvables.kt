// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

/** What is approved by itself: a piece of a bundle on one of its fingerprints, or a deployment. */
internal data class Approvable(
    /** Differs from [kind] for `values` alone: they are a workflow's or a recipe's. */
    val objectKind: String,
    val name: String,
    val kind: String,
    val fingerprint: String,
)

internal object Approvables {
    /**
     * Everything that [bundle] serves and somebody can approve: each workflow and recipe with what it uses, whether a
     * deployment reaches it or not, and the deployments of these.
     */
    fun of(bundle: Bundle): List<Approvable> {
        val deployments =
            bundle.worlds.values
                .flatMap { it.workflowDeployments }
                .map { NeededApprovals.itself(it, bundle) }
        return (NeededApprovals.ofAll(bundle).filter { it.served } + deployments)
            .map { Approvable(objectKind(it, bundle), it.name, it.kind, it.fingerprint) }
            .filter { it.kind in Approver.KINDS[it.objectKind].orEmpty() }
            .distinct()
            .sortedWith(
                compareBy(Approvable::objectKind, Approvable::name, Approvable::kind, Approvable::fingerprint),
            )
    }

    /** The values are a workflow's or a recipe's; every other kind is an object's own. */
    fun objectKind(
        need: NeededApproval,
        bundle: Bundle,
    ): String =
        bundle.pieces[need.name]
            ?.takeIf { need.kind == VALUES }
            ?.manifest
            ?.kind ?: need.kind

    /**
     * The version of the compiler that made this fingerprint in [bundle]; null when that is not known, and for a deployment,
     * whose fingerprint no compiler makes. A rule set, a context and an LLM call have no bundle of their own, so it is that
     * of the pieces that use them.
     */
    fun toolchain(
        kind: String,
        name: String,
        fingerprint: String,
        bundle: Bundle,
    ): String? =
        when (kind) {
            PieceManifest.WORKFLOW, PieceManifest.RECIPE, VALUES -> listOfNotNull(bundle.pieces[name])
            else -> bundle.pieces.values.filter { PieceUse(kind, name, fingerprint) in NeededApprovals.usesOf(it) }
        }.map { it.manifest.toolchain }
            .filter(String::isNotBlank)
            .distinct()
            .sorted()
            .joinToString()
            .ifEmpty { null }

    const val VALUES = "values"
    const val DEPLOYMENT = "deployment"
}
