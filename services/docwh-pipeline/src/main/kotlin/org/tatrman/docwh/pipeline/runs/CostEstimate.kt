// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.pipeline.runs

import org.tatrman.docwh.pipeline.compile.CallMeter
import org.tatrman.docwh.pipeline.manifest.KindHosts
import org.tatrman.docwh.pipeline.manifest.Pack
import org.tatrman.docwh.pipeline.manifest.ProcessorDef
import org.tatrman.docwh.pipeline.plan.Planner

/**
 * What a job's steps may cost: [usd], the sum of their `max_cost_per_run_usd` for one attempt of each, a step its
 * promotion runs again counted twice; [withRetriesUsd], the same with every retry of the manifests used; and
 * [unlimited], the families that pay and have no enforced limit, whose cost is in neither sum.
 */
internal class CostEstimate(
    val usd: Double,
    val withRetriesUsd: Double,
    val unlimited: List<String>,
) {
    /** For the job's detail; null when nothing in it costs. */
    fun text(): String? {
        val limited =
            "cost up to ${CallMeter.usd(usd)} USD for one attempt of each step, " +
                "${CallMeter.usd(withRetriesUsd)} USD with every retry (a step the promotion runs again counted twice)"
        val open = "no limit for ${unlimited.joinToString()}: the cost of these steps comes on top"
        return listOfNotNull(limited.takeIf { usd > 0 }, open.takeIf { unlimited.isNotEmpty() })
            .joinToString("; ")
            .ifEmpty { null }
    }

    companion object {
        /** Of [steps]: the family of each affected step, once per step. */
        fun of(
            pack: Pack,
            planner: Planner,
            sets: AffectedSets,
            steps: List<String>,
        ): CostEstimate {
            val counts = steps.groupingBy { it }.eachCount()
            val defs = counts.keys.mapNotNull { pack.processors[it] }
            // [Planner.rearmActive]: the sinks without versions that are not SHADOW, and whatever reads them
            val rearmed =
                defs
                    .filter {
                        it.manifest.kind in Planner.ACTIVE_ONLY_KINDS && planner.visibilityOf(it) == Planner.ACTIVE
                    }.map { it.family }
                    .let { if (it.isEmpty()) emptySet() else sets.familiesTransitive(it).toSet() }
            var usd = 0.0
            var withRetries = 0.0
            for (def in defs) {
                val budget = def.manifest.budget ?: continue
                val once = (budget.maxCostPerRunUsd ?: 0.0) * counts.getValue(def.family)
                val sum = if (def.family in rearmed) 2 * once else once
                usd += sum
                withRetries += sum * ((budget.retries ?: 0) + 1)
            }
            return CostEstimate(
                usd,
                withRetries,
                sets.order().filter { f ->
                    defs.any { it.family == f && !limited(it) }
                },
            )
        }

        /** Whether a run of [def] costs nothing or keeps the limit its manifest states. Nothing limits an embed. */
        private fun limited(def: ProcessorDef): Boolean =
            when {
                def.manifest.kind == Planner.EMBED_KIND -> false
                def.manifest.kind == Planner.COMPILE_KIND || def.host == KindHosts.DOCPROC_LLM ->
                    def.manifest.budget?.maxCostPerRunUsd != null
                else -> true
            }
    }
}
