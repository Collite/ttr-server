// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import java.time.Duration

/** The program mode whose runs are clocked by `budget_sync` (D-192); every other mode is clocked by `budget_batch`. */
internal const val ON_EVENT_MODE = "on_event"

/**
 * The one budget rule of the run clock (D-192, contracts "Amendment 2026-11-14"): an `on_event` run is clocked by its
 * sync → batch → default budget, every other run (and every pre-V10 row, mode null) by batch → sync → default. The
 * claim's expiry and the abandonment sweep both read it, so they never disagree about one run.
 */
internal fun runBudget(
    mode: String?,
    syncMs: Long?,
    batchMs: Long?,
    defaultBudget: Duration,
): Duration {
    val ms = if (mode == ON_EVENT_MODE) syncMs ?: batchMs else batchMs ?: syncMs
    return ms?.let(Duration::ofMillis) ?: defaultBudget
}
