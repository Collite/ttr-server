// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.tatrman.automation.bundle.ManifestColumn

/** What rows hold is counted, and the shapes that were measured fall on their sides of the bound. */
class HeldRowsSpec :
    StringSpec({
        /** Seventy percent of the heap that the service has at its chart's values. */
        val most = 448L * 1024 * 1024 / 100 * 70

        /** Four parts of the most rows that one read may have; true when they were let through. */
        fun fits(row: List<Any?>): Boolean {
            val held = HeldRows(most)
            return runCatching { repeat(4 * 9_999) { held.add(row) } }.isSuccess
        }

        "texts of the size of four whole messages fit, with one byte a character and with two" {
            fits(listOf(1L, 2L, "active", "x".repeat(3_300))) shouldBe true
            fits(listOf(1L, 2L, "active", "ž" + "x".repeat(3_300))) shouldBe true
        }

        "as many bytes of numbers do not" {
            fits(List(406) { it.toLong() }) shouldBe false
            // Half the numbers, twice the size of each.
            fits(List(200) { "$it.00".toBigDecimal() }) shouldBe false
            fits(List(100) { it.toLong() }) shouldBe true
        }

        "the rows are counted while they are read, and the read stops there" {
            val rows = List(100) { listOf<Any?>(it.toLong()) }
            val stream = ArrowTables.encode(Table(listOf(ManifestColumn("a", "int")), rows))
            val held = HeldRows(150 * 30)
            ArrowTables.decode(listOf(stream), held = held).rows shouldBe rows
            // The second one shares the count, and stops at the first row over it.
            val stopped = shouldThrow<TooMuchHeld> { ArrowTables.decode(listOf(stream), held = held) }
            stopped.bytes shouldBe 151 * 30
        }
    })
