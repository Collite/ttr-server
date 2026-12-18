// SPDX-License-Identifier: Apache-2.0
package org.tatrman.docwh.store.retrieval

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlin.random.Random

/**
 * MMR keeps each candidate's max similarity to the picked as it goes: the same selection as asking
 * every candidate against every pick each round, at about `pool · k` similarities instead of `pool · k²`.
 */
class MmrSpec :
    FunSpec({
        fun pool(
            n: Int,
            random: Random,
        ) = List(n) { i ->
            Fused(Candidate(chunk = null, pageId = i.toLong(), text = "c$i"), random.nextDouble(), RetrievalLead.VECTOR)
        }

        /** The selection as written before: each round, every candidate's max similarity to every pick. */
        fun reference(
            ranked: List<Fused>,
            k: Int,
            lambda: Double,
            similarity: (Fused, Fused) -> Double,
        ): List<Fused> {
            val top = ranked.maxOf { it.score }.takeIf { it > 0 } ?: 1.0
            val left = ranked.toMutableList()
            val picked = mutableListOf<Fused>()
            while (picked.size < k && left.isNotEmpty()) {
                var next = left.first()
                var best = Double.NEGATIVE_INFINITY
                for (c in left) {
                    val value =
                        lambda * (c.score / top) - (1 - lambda) * (picked.maxOfOrNull { similarity(c, it) } ?: 0.0)
                    if (value > best) {
                        best = value
                        next = c
                    }
                }
                picked += next
                left.remove(next)
            }
            return picked
        }

        test("the same picks as asking every pick each round, including negative similarities and ties") {
            val random = Random(194)
            repeat(50) { round ->
                val ranked = pool(30, random)
                val sims = HashMap<Pair<Long, Long>, Double>()
                // symmetric, in [-1, 1], and coarse, so ties happen
                val similarity = { a: Fused, b: Fused ->
                    val key =
                        minOf(a.candidate.pageId!!, b.candidate.pageId!!) to
                            maxOf(a.candidate.pageId!!, b.candidate.pageId!!)
                    sims.getOrPut(key) { (random.nextInt(-4, 5)) / 4.0 }
                }
                listOf(0.0, 0.3, 0.7, 1.0).forEach { lambda ->
                    val k = 1 + round % 12
                    Mmr.select(ranked, k, lambda, similarity) shouldBe reference(ranked, k, lambda, similarity)
                }
            }
        }

        test("a pool of 150 at k = 50 costs at most pool · k similarities") {
            val ranked = pool(150, Random(7))
            var calls = 0
            Mmr
                .select(ranked, 50, 0.5) { a, b ->
                    calls++
                    if ((a.candidate.pageId!! + b.candidate.pageId!!) % 3 == 0L) 0.9 else 0.1
                }.size shouldBe 50
            calls shouldBeLessThanOrEqual 150 * 50 // the round-by-round form asked Σ (150 − p) · p ≈ 143 000
        }
    })
