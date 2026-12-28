// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.bundle

import java.time.Instant

/**
 * The approvals a deployment's staleness reads (D-60): is there an `approved` row of this kind for this object
 * under exactly this fingerprint. Kinds: `recipe` (the text fp), `values` (the values fp), `program`, `deployment`.
 * The ledger's `approvals` table answers in the service; P2 writes the rows.
 */
fun interface ApprovalReader {
    fun approved(
        kind: String,
        obj: String,
        fp: String,
    ): Boolean

    /** Who gave the most recent approval of this fingerprint, and when; null when there is none, or it is not kept. */
    fun given(
        kind: String,
        obj: String,
        fp: String,
    ): GivenApproval? = null

    /** The most recent approved fingerprint, for a stale response; null when no approval exists. */
    fun latestApproved(
        kind: String,
        obj: String,
    ): String? = null

    /** D-185: the toolchain of the most recent approved row of [kind] and [obj]; null when none, or none recorded. */
    fun latestToolchain(
        kind: String,
        obj: String,
    ): String? = null

    /**
     * The approvals of [objects] read once, to answer many questions from (a descriptor asks four per
     * deployment). The default asks each question of this reader.
     */
    fun snapshot(objects: Collection<String>): ApprovalReader = this
}

data class GivenApproval(
    val by: String,
    val at: Instant,
)

/** Which of a deployment's fingerprints lack an approval — empty = not stale. */
data class Staleness(
    val unapproved: List<String>,
    val coverage: Map<String, CoverageKind> = emptyMap(),
) {
    val stale: Boolean get() = unapproved.isNotEmpty() || coverage.isNotEmpty()

    companion object {
        /** D-60's three: the recipe (text + values), the program, the deployment itself. */
        fun of(
            bundle: Bundle,
            deployment: String,
            approvals: ApprovalReader,
        ): Staleness {
            val d = bundle.deployments[deployment] ?: return Staleness(listOf("deployment"))
            val missing = mutableListOf<String>()
            val coverage = linkedMapOf<String, CoverageKind>()
            for (p in bundle.programsOf(d)) {
                val program = bundle.programs[p]
                val recipe = program?.recipe?.let { bundle.recipes[it] }
                if (recipe != null) {
                    val fps = recipe.recipe.fingerprints
                    recipe.coverage.coverage?.let { coverage[recipe.name] = it }
                    if (!approvals.approved("recipe", recipe.name, fps.text)) missing += "recipe ${recipe.name}"
                    if (!approvals.approved("values", recipe.name, fps.values)) missing += "values ${recipe.name}"
                }
                val fp = bundle.programFps[p]
                if (fp == null || !approvals.approved("program", p, fp)) missing += "program $p"
            }
            val fp = bundle.deploymentFps[deployment]
            if (fp == null || !approvals.approved("deployment", deployment, fp)) missing += "deployment $deployment"
            return Staleness(missing.distinct(), coverage)
        }
    }
}
