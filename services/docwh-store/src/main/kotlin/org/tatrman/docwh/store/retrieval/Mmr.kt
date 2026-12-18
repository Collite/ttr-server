// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import kotlin.math.sqrt

/**
 * Maximal marginal relevance (`mmr: λ`): pick [k] from the ranked pool one at a time, each time the
 * candidate maximizing `λ · relevance − (1 − λ) · max similarity to those already picked`, relevance being the fused
 * score scaled to [0, 1]. λ = 1 is the plain ranking; lower λ trades relevance for diversity — a near-duplicate of a
 * picked chunk falls behind a different one.
 *
 * Each candidate's max similarity to the picked is kept as it goes and updated against the last pick only, so a
 * selection costs about `pool · k` similarities, not `pool · k²`.
 */
object Mmr {
    fun select(
        ranked: List<Fused>,
        k: Int,
        lambda: Double,
        similarity: (Fused, Fused) -> Double,
    ): List<Fused> {
        if (ranked.isEmpty()) return emptyList()
        val top = ranked.maxOf { it.score }.takeIf { it > 0 } ?: 1.0
        val left = ranked.indices.toMutableList() // positions in the pool, in its order
        val redundancy = DoubleArray(ranked.size) { Double.NEGATIVE_INFINITY } // max similarity to the picked
        val picked = mutableListOf<Fused>()
        while (picked.size < k && left.isNotEmpty()) {
            // the first of equals wins: the pool's own order breaks ties
            var nextAt = 0
            var best = Double.NEGATIVE_INFINITY
            left.forEachIndexed { at, i ->
                val r = if (picked.isEmpty()) 0.0 else redundancy[i]
                val value = lambda * (ranked[i].score / top) - (1 - lambda) * r
                if (value > best) {
                    best = value
                    nextAt = at
                }
            }
            val chosen = ranked[left.removeAt(nextAt)]
            picked += chosen
            if (picked.size <
                k
            ) {
                left.forEach { i -> redundancy[i] = maxOf(redundancy[i], similarity(ranked[i], chosen)) }
            }
        }
        return picked
    }

    fun cosine(
        a: FloatArray,
        b: FloatArray,
    ): Double {
        if (a.isEmpty() || a.size != b.size) return 0.0
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        val d = sqrt(na) * sqrt(nb)
        return if (d == 0.0) 0.0 else dot / d
    }

    fun jaccard(
        a: Set<String>,
        b: Set<String>,
    ): Double {
        if (a.isEmpty() && b.isEmpty()) return 0.0
        return (a intersect b).size.toDouble() / (a union b).size
    }
}
