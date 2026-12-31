// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.delivery

import org.tatrman.automation.journal.exec
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import java.sql.Connection
import java.time.Duration
import java.util.UUID

/** Which of a run's decisions a person looks at. */
internal object ReviewDraw {
    /**
     * Draws from the decisions of a run that is sealed on this connection, by the rates of its admission; an item is
     * shown for as long as [kept]. It is one statement in the ledger, for a run can have a hundred thousand decisions.
     */
    fun draw(
        c: Connection,
        run: UUID,
        kept: Duration,
    ) {
        c.exec(statement, kept.toSeconds(), run)
    }

    private fun half(at: Int) = "('x' || encode(substring(h.digest FROM $at FOR 4), 'hex'))::bit(32)::bigint"

    /**
     * SHA-256 over the run's id, the step's path and the candidate's hash, a line for each; its first 8 bytes as a
     * number without a sign, modulo 10,000. The whole does not fit a bigint, so it is read as two halves: 2^32 is 7,296
     * modulo 10,000.
     */
    private val number = "((${half(1)} % 10000) * 7296 + ${half(5)}) % 10000"

    /**
     * A candidate with several verdicts is one item, by the highest rate among its routes and the first of two equal
     * ones. A refused one has no route. A trial on a preview is always a dry run (`runs_trial`), so it needs no condition
     * of its own. The rate is a decimal: 0.0079 * 10000 in floating point is more than 79.
     */
    private val statement =
        "INSERT INTO automation.review_items (run_id, step_path, candidate_hash, candidate, route, because, rate, " +
            "drawn_at, kept_until) " +
            "SELECT d.run_id, d.step_path, d.candidate_hash, d.candidate, d.route, d.because, d.rate, d.sealed_at, " +
            "d.sealed_at + ? * interval '1 second' " +
            "FROM (SELECT DISTINCT ON (v.step_path, v.candidate_hash) v.run_id, v.step_path, v.candidate_hash, " +
            "v.candidate, v.route, v.because, s.value::numeric AS rate, r.sealed_at " +
            "FROM automation.runs r CROSS JOIN LATERAL jsonb_each_text(r.review) s " +
            "JOIN automation.verdict_rows v ON v.run_id = r.id AND v.route = s.key " +
            "WHERE r.id = ? AND r.kind = '$RUN_KIND_WORKFLOW' AND r.dry_run IS NOT TRUE " +
            "ORDER BY v.step_path, v.candidate_hash, s.value::numeric DESC, v.ordinal) d " +
            "CROSS JOIN LATERAL (SELECT sha256(convert_to(" +
            "concat_ws(chr(10), d.run_id, d.step_path, d.candidate_hash), 'UTF8')) AS digest) h " +
            "WHERE $number < d.rate * 10000"
}
