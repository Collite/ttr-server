// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

/** Why a step is not performed: as its row says it, and as the run's failure does. In the order in which they count. */
internal enum class Cause(
    val heldBy: String,
    val kind: String,
) {
    CANCEL("cancel", "cancelled"),
    DEADLINE("deadline", "deadline"),
    PAUSE("pause", "paused"),
}

/** What ends the run whatever its step is; null while it goes on. */
internal val LockedRun.ending: Cause?
    get() =
        when {
            cancelled -> Cause.CANCEL
            late -> Cause.DEADLINE
            else -> null
        }

/**
 * The one check before a step is performed and before each of its sends, on the connection that holds the run's row. A
 * cancel and the deadline hold every step. The pause holds only a write that [leaves], and is read after the row is locked.
 */
internal class Gate(
    private val pause: Pause,
) {
    fun holds(
        c: java.sql.Connection,
        run: LockedRun,
        leaves: Boolean,
    ): Cause? = run.ending ?: Cause.PAUSE.takeIf { leaves && pause.holds(c) }
}
