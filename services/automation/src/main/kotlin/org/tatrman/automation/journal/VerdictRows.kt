// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.journal

import org.tatrman.automation.workflow.Verdicts
import java.sql.Connection
import java.util.UUID

/** The verdicts of a run's decisions, a row for each: `automation.verdict_rows`. */
internal object VerdictRows {
    /** Leaves exactly these rows of the step, on the connection of whoever finishes it. */
    fun replace(
        c: Connection,
        run: UUID,
        path: String,
        verdicts: Verdicts,
    ) {
        c.exec("DELETE FROM automation.verdict_rows WHERE run_id = ? AND step_path = ?", run, path)
        c
            .prepareStatement(
                "INSERT INTO automation.verdict_rows (run_id, step_path, candidate_hash, ordinal, candidate, route, " +
                    "because, \"values\", refused) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb, ?::jsonb)",
            ).use { insert ->
                for (row in verdicts.rows) {
                    listOf(
                        run,
                        path,
                        row.hash,
                        row.ordinal,
                        row.candidate.toString(),
                        row.route,
                        row.because,
                        if (verdicts.withValues) row.values.toString() else null,
                        row.refused?.json()?.toString(),
                    ).forEachIndexed { i, value -> insert.setObject(i + 1, value) }
                    insert.addBatch()
                }
                insert.executeBatch()
            }
    }
}
