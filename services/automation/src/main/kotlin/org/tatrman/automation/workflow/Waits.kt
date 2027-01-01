// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import java.time.Duration
import kotlin.random.Random

/**
 * The waits of one caller between its sends. The first is 200 ms, and each further one twice as long, up to [longest]
 * where there is one. Each wait is drawn anew between that length and one and a half of it, so callers that were
 * refused at the same moment do not come back at the same moment.
 */
internal class Waits(
    /** For a caller whose sending only the step's time ends. Where the number of sends ends it, there is none. */
    private val longest: Duration? = null,
    /** From 0 up to, but not including, 1. */
    private val chance: () -> Double = AT_RANDOM,
) {
    private var length = FIRST

    /** The next wait; each call draws one. */
    fun next(): Duration {
        val wait = length.plusNanos((length.toNanos() / 2 * chance()).toLong())
        val doubled = length.multipliedBy(2)
        length = longest?.let { minOf(it, doubled) } ?: doubled
        return wait
    }

    companion object {
        private val FIRST: Duration = Duration.ofMillis(200)

        /** For a write and a read that are sent again as long as the step has time. */
        val LONGEST: Duration = Duration.ofSeconds(5)

        val AT_RANDOM: () -> Double = { Random.nextDouble() }
    }
}
