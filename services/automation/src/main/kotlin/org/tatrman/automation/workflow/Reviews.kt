// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.tatrman.automation.api.RequestErrorCode
import org.tatrman.automation.api.RequestRefused
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.lockRun
import org.tatrman.automation.journal.protocol
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/**
 * The decisions that were drawn for a person: the open ones, those with a verdict, and the verdict. An item whose time
 * is over is not there any more, by the database's clock. A verdict is a record; nothing that the run did changes by it.
 */
class Reviews(
    private val db: DataSource,
    /** How many items one page looks at. */
    private val lookedAt: Int = 5_000,
) {
    enum class State(
        val wire: String,
        internal val sql: String,
    ) {
        OPEN("open", "i.verdict IS NULL"),
        DONE("done", "i.verdict IS NOT NULL"),
        ;

        companion object {
            fun of(wire: String): State? = entries.firstOrNull { it.wire == wire }
        }
    }

    enum class Verdict(
        val wire: String,
    ) {
        CONFIRMED("confirmed"),
        WRONG("wrong"),
        ;

        companion object {
            fun of(wire: String): Verdict? = entries.firstOrNull { it.wire == wire }
        }
    }

    data class Filter(
        val state: State,
        /** The name of what was asked for, a workflow or a recipe. */
        val workflow: String? = null,
        /** The route of the item itself, not another one that the candidate got beside it. */
        val route: String? = null,
    )

    /** Who judges. The realm's [subject] is the person; the [name] is shown, and can change or go to somebody else. */
    data class Reviewer(
        val name: String,
        val issuer: String,
        val subject: String,
    )

    /**
     * The newest first, at most [size] of them, and `next` when there may be more: the cursor [after] which to go on.
     * The filter is asked of [lookedAt] items, so a page can have fewer than [size], or none, and still a `next`.
     */
    fun page(
        filter: Filter,
        after: PageCursor?,
        size: Int,
    ): JsonObject {
        val conditions = mutableListOf(filter.state.sql, KEPT)
        val values = mutableListOf<Any>()

        fun where(
            condition: String,
            vararg given: Any,
        ) {
            conditions += condition
            values.addAll(given)
        }
        after?.let { where("(i.drawn_at, i.id) < (?, ?)", it.at.atOffset(ZoneOffset.UTC), it.id) }
        val (within, given) = conditions.joinToString(" AND ") to values.toList()
        filter.workflow?.let { where("r.recipe = ?", it) }
        filter.route?.let { where("i.route = ?", it) }
        return db.readCommitted { c ->
            val last = last(c, within, given)
            last?.let { where("(i.drawn_at, i.id) >= (?, ?)", it.at.atOffset(ZoneOffset.UTC), it.id) }
            val found = items(c, conditions.joinToString(" AND "), values, size + 1)
            val shown = found.take(size)
            buildJsonObject {
                put("items", JsonArray(shown.map { it.json }))
                (if (found.size > size) shown.last().cursor else last)?.let { put("next", it.text()) }
            }
        }
    }

    /**
     * Writes the one verdict of the item, there and in the run's protocol. The same verdict by the same person again
     * changes nothing and is answered with what is stored; any other is refused, and says who gave the first and when.
     */
    fun judge(
        item: UUID,
        verdict: Verdict,
        note: String?,
        reviewer: Reviewer,
    ): JsonObject =
        db.readCommitted { c ->
            val run =
                c
                    .query("SELECT run_id FROM automation.review_items WHERE id = ?", item) {
                        it.getObject(1, UUID::class.java)
                    }.singleOrNull() ?: unknown()
            // The entries of a run's protocol are numbered under this lock.
            lockRun(c, run)
            val written =
                c.exec(
                    "UPDATE automation.review_items i SET verdict = ?, note = ?, reviewer = ?, reviewer_issuer = ?, " +
                        "reviewer_subject = ?, at = clock_timestamp() WHERE i.id = ? AND i.verdict IS NULL AND $KEPT",
                    verdict.wire,
                    note,
                    reviewer.name,
                    reviewer.issuer,
                    reviewer.subject,
                    item,
                ) == 1
            val stored = items(c, "i.id = ? AND $KEPT", listOf(item), 1).singleOrNull() ?: unknown()
            if (written) {
                val entry = mapOf("what" to JsonPrimitive("review")) + stored.json.filterKeys(IN_THE_PROTOCOL::contains)
                protocol(c, run, "addendum", JsonObject(entry))
            } else if (stored.verdict != verdict.wire || stored.reviewer != reviewer.issuer to reviewer.subject) {
                throw RequestRefused(
                    RequestErrorCode.REVIEW_DONE,
                    "the item has its verdict already",
                    JsonObject(stored.json.filterKeys(setOf("verdict", "reviewer", "at")::contains)),
                )
            }
            stored.json
        }

    private fun unknown(): Nothing =
        throw RequestRefused(RequestErrorCode.REQUEST_UNKNOWN, "there is no such item to review")

    /** The last of the [lookedAt] items that a page looks at; null when there are not so many. */
    private fun last(
        c: Connection,
        within: String,
        given: List<Any>,
    ): PageCursor? =
        c
            .query(
                "SELECT i.id, i.drawn_at FROM automation.review_items i WHERE $within " +
                    "ORDER BY i.drawn_at DESC, i.id DESC OFFSET ${lookedAt - 1} LIMIT 1",
                *given.toTypedArray(),
                read = ::cursor,
            ).singleOrNull()

    private class Item(
        val cursor: PageCursor,
        val json: JsonObject,
        val verdict: String?,
        /** The issuer and the subject of the person. */
        val reviewer: Pair<String?, String?>,
    )

    private fun items(
        c: Connection,
        where: String,
        values: List<Any>,
        most: Int,
    ): List<Item> =
        c.query(
            "SELECT i.id, i.drawn_at, i.run_id, r.recipe, r.workflow, i.step_path, i.candidate::text, i.route, " +
                "i.because, i.rate, i.kept_until, i.verdict, i.note, i.reviewer, i.at, i.reviewer_issuer, " +
                "i.reviewer_subject, (SELECT jsonb_agg(jsonb_build_object('route', v.route, 'because', v.because) " +
                "ORDER BY v.ordinal)::text FROM automation.verdict_rows v WHERE v.run_id = i.run_id " +
                "AND v.step_path = i.step_path AND v.candidate_hash = i.candidate_hash) " +
                "FROM automation.review_items i JOIN automation.runs r ON r.id = i.run_id " +
                "WHERE $where ORDER BY i.drawn_at DESC, i.id DESC LIMIT $most",
            *values.toTypedArray(),
        ) { Item(cursor(it), json(it), it.getString(12), it.getString(16) to it.getString(17)) }

    private fun json(row: ResultSet): JsonObject =
        buildJsonObject {
            put("itemId", row.getString(1))
            put("runId", row.getString(3))
            // As the run's result names it.
            if (row.getString(5) == SingleRecipe.WORKFLOW) {
                put("recipe", row.getString(4))
            } else {
                put("workflow", row.getString(5))
            }
            put("step", row.getString(6))
            put("candidate", Json.parseToJsonElement(row.getString(7)))
            put("route", row.getString(8))
            put("because", row.getString(9))
            // All that the step decided of the candidate: it is the whole that a person judges.
            put("decisions", Json.parseToJsonElement(row.getString(18)))
            put("rate", row.getBigDecimal(10).stripTrailingZeros())
            put("drawnAt", row.instant(2))
            put("keptUntil", row.instant(11))
            row.getString(12)?.let { verdict ->
                put("verdict", verdict)
                row.getString(13)?.let { put("note", it) }
                put("reviewer", row.getString(14))
                put("at", row.instant(15))
            }
        }

    private fun cursor(row: ResultSet) =
        PageCursor(row.getObject(2, OffsetDateTime::class.java).toInstant(), row.getObject(1, UUID::class.java))

    private fun ResultSet.instant(column: Int): String =
        getObject(column, OffsetDateTime::class.java).toInstant().toString()

    private companion object {
        const val KEPT = "i.kept_until > clock_timestamp()"

        /** A run can have several items, of one candidate too, so an entry says which one it is about. */
        val IN_THE_PROTOCOL = setOf("itemId", "step", "candidate", "route", "verdict", "note", "reviewer", "at")
    }
}
