// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.tatrman.automation.LedgerTestDb
import org.tatrman.automation.delivery.Sealing
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import java.security.MessageDigest
import java.util.UUID
import javax.sql.DataSource

/**
 * Runs whose decisions are written into the ledger by hand, and sealed by the service's own code: the draw is a number
 * from the run's id, so a spec that knows which decision is drawn has to give the id.
 */
class DrawnRuns(
    val db: DataSource = LedgerTestDb.ready().getDataSource(),
) {
    class Decision(
        val hash: String,
        val route: String?,
        val step: String = "decide",
        val candidate: String = """{"order": 1}""",
        val ordinal: Int = 0,
    )

    /** One run that has not ended, with [review] as its admission left it; null is one of an earlier version. */
    fun open(
        review: Map<String, String>?,
        decisions: List<Decision>,
        id: UUID = UUID.randomUUID(),
        workflow: String = "release_each",
        recipe: String = workflow,
        kind: String = "workflow",
        dryRun: Boolean = false,
        slot: String? = null,
    ): UUID {
        db.readCommitted { c ->
            c.exec(
                "INSERT INTO automation.runs (id, recipe, status, kind, client, request_id, content_hash, key, " +
                    "workflow, deadline, dry_run, review, raw_call, slot, slot_issuer, slot_subject, world) " +
                    "VALUES (?, ?, 'running', ?, 'drawn', ?, 'h', '{}', ?, clock_timestamp() + interval '1 hour', " +
                    "?, ?::jsonb, ?::jsonb, ?, ?, ?, ?)",
                id,
                recipe,
                kind,
                "$id",
                workflow,
                dryRun,
                review?.let { "${JsonObject(it.mapValues { (_, rate) -> JsonPrimitive(rate) })}" },
                if (kind == "raw") "{}" else null,
                slot,
                slot?.let { "issuer" },
                slot?.let { "subject" },
                slot?.let { "hero" },
            )
            for (d in decisions) {
                c.exec(
                    "INSERT INTO automation.verdict_rows (run_id, step_path, candidate_hash, ordinal, candidate, " +
                        "route, because, refused) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?::jsonb)",
                    id,
                    d.step,
                    d.hash,
                    d.ordinal,
                    d.candidate,
                    d.route,
                    d.route?.let { "because ${d.ordinal}" },
                    if (d.route == null) """{"reason": "no_row"}""" else null,
                )
            }
        }
        return id
    }

    /** One run that has ended, with an item for each of [decisions] whose route is in [review] with the rate 1. */
    fun sealed(
        review: Map<String, String>?,
        decisions: List<Decision>,
        id: UUID = UUID.randomUUID(),
        workflow: String = "release_each",
        recipe: String = workflow,
    ): UUID = open(review, decisions, id, workflow, recipe).also { Sealing(db).seal(it, null, null) }

    /** `step hash route rate because` per item of [run]. */
    fun items(run: UUID): List<String> =
        db.readCommitted { c ->
            c.query(
                "SELECT concat_ws(' ', step_path, candidate_hash, route, rate, because) FROM automation.review_items " +
                    "WHERE run_id = ? ORDER BY step_path, candidate_hash",
                run,
            ) { it.getString(1) }
        }

    fun execute(
        sql: String,
        vararg args: Any?,
    ): Int = db.readCommitted { it.exec(sql, *args) }

    /** How many entries of [section] the protocol of [run] has. */
    fun entries(
        run: UUID,
        section: String,
    ): Int =
        db.readCommitted { c ->
            c
                .query("SELECT count(*) FROM automation.run_protocol WHERE run = ? AND section = ?", run, section) {
                    it.getInt(1)
                }.single()
        }

    companion object {
        fun hash(text: String): String =
            MessageDigest
                .getInstance("SHA-256")
                .digest(text.toByteArray())
                .joinToString("") { "%02x".format(it) }
    }
}
