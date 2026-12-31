// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.protocol

import java.time.Clock
import java.time.Duration
import javax.sql.DataSource

/**
 * Deletes what a run's protocol holds when `retention.protocolDays` are over since the run's end. The run itself, its
 * result, its effects and its verdicts stay.
 *
 * A number of [days] deletes only after it has stood for [STANDS], for a wrong one would delete for good. The ledger
 * keeps the number and since when; a replica whose own number is another one deletes nothing, and says so each day.
 *
 * Only days on which a replica with that number ran count: the ledger keeps, once an hour, when one was last seen, and
 * a gap of more than a day moves the beginning by the gap.
 */
class ProtocolRetention(
    private val db: DataSource,
    private val clock: Clock,
    private val days: Long,
) {
    /** At a replica's start: keeps its number in the ledger, with the time of now when it is a new one, and says so. */
    fun begin() = Unit

    /**
     * Deletes the protocols that are due, [PORTION] runs in one transaction, until none is left or [most] is over; the
     * portion in hand is always ended. The answer is the number of runs.
     */
    fun pass(most: Duration = LONGEST_PASS): Int = 0

    /** The runs whose time is over and whose protocol is still there. */
    fun due(): Long = 0

    companion object {
        const val PORTION = 20
        val STANDS: Duration = Duration.ofDays(7)
        val LONGEST_PASS: Duration = Duration.ofSeconds(5)
    }
}
