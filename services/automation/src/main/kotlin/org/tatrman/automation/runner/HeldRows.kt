// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicLong

/** The rows would hold more than they may. [bytes] is what they held when that was seen. */
internal class TooMuchHeld(
    val bytes: Long,
    val most: Long,
) : RuntimeException("$bytes bytes are held, and $most may be", null, false, false) {
    /** For a message. Rounded up, so that what is over the most is seldom told as the same number. */
    fun megabytes(): String {
        fun Long.rounded() = (this + 999_999) / 1_000_000
        return "${bytes.rounded()} MB when it was stopped, and ${most.rounded()} MB is the most"
    }
}

/**
 * Counts what rows hold in the heap while they are read, over all the reads that share it, and stops them above [most]:
 * by their values and texts, because a message's bytes do not say it.
 */
class HeldRows(
    private val most: Long,
) {
    private val count = AtomicLong()
    private val turn = Mutex()

    val bytes: Long get() = count.get()

    fun add(row: List<Any?>) {
        val now = count.addAndGet(row.sumOf(::weight))
        if (now > most) throw TooMuchHeld(now, most)
    }

    /**
     * The reads that share the count become rows one after the other. So while the rows grow, the messages go; together the
     * rows would grow beside every message.
     */
    suspend fun <T> oneAtATime(read: suspend () -> T): T = turn.withLock { read() }

    internal companion object {
        /** Its place in the row. */
        private const val PLACE = 5L

        /**
         * The bytes of one value: its place and its objects, on a JVM with short references. What was measured after the
         * service's own reading agrees with them: null, truth value or small whole number 5, larger one 29, time 77 and
         * with a zone 101, decimal 109 to 117, a text of 10 letters 61 and of 80 letters 125.
         */
        fun weight(value: Any?): Long =
            PLACE +
                when (value) {
                    null, is Boolean -> 0
                    // The JVM has one object of each of these for all.
                    is Long -> if (value in -128..127) 0 else 24
                    is String -> 24 + array(if (value.all { it.code < 256 }) value.length else 2 * value.length)
                    is BigDecimal -> 104
                    is LocalDateTime -> 72
                    is OffsetDateTime -> 96
                    else -> 24
                }

        /** An array of so many [bytes] with its head, in the steps of eight in which the JVM gives memory. */
        private fun array(bytes: Int): Long = (16L + bytes + 7) / 8 * 8
    }
}
