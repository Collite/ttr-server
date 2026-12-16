// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.ledger

import java.time.Instant

/** A terminal transition's values from the ledger's committing transaction. */
data class TerminalRun(
    val recipe: String,
    val kind: String,
    val status: RunStatus,
    val startedAt: Instant,
    val endedAt: Instant,
)
