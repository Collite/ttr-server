// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import java.time.Duration
import kotlin.random.Random

/** The waits between two sends, with the chance handed in. */
class WaitsSpec :
    StringSpec({
        fun Waits.first(many: Int) = List(many) { next().toMillis() }

        "each wait is twice the one before, and without a longest one there is no end to that" {
            Waits(chance = { 0.0 }).first(10) shouldContainExactly
                listOf(200L, 400L, 800L, 1_600L, 3_200L, 6_400L, 12_800L, 25_600L, 51_200L, 102_400L)
        }

        "with a longest one they grow up to it, and stay there" {
            Waits(Duration.ofSeconds(5), { 0.0 }).first(8) shouldContainExactly
                listOf(200L, 400L, 800L, 1_600L, 3_200L, 5_000L, 5_000L, 5_000L)
        }

        "a wait gets up to half of its length more, never less, and the next one does not grow by it" {
            Waits(Duration.ofSeconds(5), { 0.5 }).first(7) shouldContainExactly
                listOf(250L, 500L, 1_000L, 2_000L, 4_000L, 6_250L, 6_250L)
        }

        "the chance is asked anew for each wait" {
            val drawn = mutableListOf(0.0, 0.5, 0.0, 0.25)
            Waits(chance = { drawn.removeFirst() }).first(4) shouldContainExactly listOf(200L, 500L, 800L, 1_800L)
            drawn.size shouldBe 0
        }

        "whatever is drawn, a wait lies between its length and one and a half of it" {
            val lengths = listOf(200L, 400L, 800L, 1_600L, 3_200L, 5_000L, 5_000L, 5_000L)
            for (seed in 1..200) {
                val chance = Random(seed)
                Waits(Duration.ofSeconds(5)) { chance.nextDouble() }.first(lengths.size).zip(lengths) { wait, length ->
                    withClue("seed $seed, length $length") { wait shouldBeInRange length..length * 3 / 2 }
                }
            }
        }

        "what a service draws lies from 0 up to 1, and is not the same each time" {
            val drawn = List(100) { Waits.AT_RANDOM() }
            drawn.all { it >= 0.0 && it < 1.0 } shouldBe true
            (drawn.toSet().size > 90) shouldBe true
        }

        "callers that are refused at the same moment come back at different ones" {
            val times =
                (1..8).map { caller ->
                    val chance = Random(caller)
                    Waits(Duration.ofSeconds(5)) { chance.nextDouble() }.first(5).sum()
                }
            times.toSet().size shouldBe 8
        }
    })
