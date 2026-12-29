// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicLong

/** The rows would hold more than they may. [bytes] is what they held when that was seen. */
internal class TooMuchHeld(
    val bytes: Long,
    val most: Long,
) : RuntimeException("$bytes bytes are held, and $most may be", null, false, false)

/**
 * Counts what rows hold in the heap while they are read, over all the reads that share it, and stops them above [most]:
 * by their values and texts, because a message's bytes do not say it. A number of eight bytes holds four times that.
 */
class HeldRows(
    private val most: Long,
) {
    private val bytes = AtomicLong()

    fun add(row: List<Any?>) {
        val now = bytes.addAndGet(row.sumOf(::weight))
        if (now > most) throw TooMuchHeld(now, most)
    }

    internal companion object {
        /**
         * The value's place in its row, and its share of what a table takes while it is loaded into the database. With
         * it a whole number weighs 30 bytes, as was measured over four parts of 400 such columns.
         */
        private const val PLACE = 14L

        /** The objects' sizes on a JVM with short references; a text has one byte a character, or two when one needs it. */
        fun weight(value: Any?): Long =
            PLACE +
                when (value) {
                    null, is Boolean -> 0
                    is String -> 40L + if (value.all { it.code < 256 }) value.length else 2 * value.length
                    is BigDecimal -> 104
                    is LocalDate -> 24
                    is LocalDateTime -> 72
                    is OffsetDateTime -> 104
                    else -> 16
                }
    }
}
