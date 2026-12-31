// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.workflow

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.RUN_KIND_CALL
import org.tatrman.automation.ledger.RUN_KIND_RAW
import org.tatrman.automation.ledger.RUN_KIND_WORKFLOW
import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID
import javax.sql.DataSource

/**
 * The runs as an operator sees them: which there are, the step each is in, and the steps of one. They are read from the
 * ledger and the journal, never from the engine's tables. Nothing that a run has read is in it, no output, and of what
 * it was asked only the key.
 */
class Instances(
    private val db: DataSource,
    /** How many runs one page looks at. The pool is the one that requests are admitted on, so no look may be long. */
    private val lookedAt: Int = 5_000,
    /** How many steps of a run are answered. */
    private val mostSteps: Int = 5_000,
) {
    /** The states of a run, with the condition on its row. */
    enum class State(
        val wire: String,
        internal val sql: String,
    ) {
        RUNNING("running", "r.sealed_at IS NULL"),
        DONE("done", "r.sealed_at IS NOT NULL AND r.status = 'closed' AND r.partial IS NOT TRUE"),
        PARTIAL("partial", "r.sealed_at IS NOT NULL AND r.status = 'closed' AND r.partial"),
        FAILED("failed", "r.sealed_at IS NOT NULL AND r.status = 'failed'"),
        ;

        companion object {
            fun of(wire: String): State? = entries.firstOrNull { it.wire == wire }
        }
    }

    /** Which runs are listed; what is null is not asked. Trials are listed only by their [slot]. */
    data class Filter(
        val state: State? = null,
        /** The name of what was asked for: a workflow, a recipe, or the operation of a direct call. */
        val workflow: String? = null,
        val origin: String? = null,
        val dryRun: Boolean? = null,
        /** The branch of a preview; null for the runs that are no trial. */
        val slot: String? = null,
        /** The start of a run: from here on, and before [to]. */
        val from: Instant? = null,
        val to: Instant? = null,
    )

    /** The last run that a page has looked at. A run that begins later is newer, and is on no page after it. */
    data class Cursor(
        val startedAt: Instant,
        val run: UUID,
    ) {
        fun text(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString("$startedAt $run".toByteArray(UTF_8))

        companion object {
            /** Null for a text that no page has given. */
            fun of(text: String): Cursor? =
                runCatching {
                    val (at, run) =
                        Base64
                            .getUrlDecoder()
                            .decode(text)
                            .toString(UTF_8)
                            .split(' ')
                    Cursor(Instant.parse(at), UUID.fromString(run)).takeIf {
                        // The database knows fewer years than the text can name.
                        it.text() == text && it.startedAt.atOffset(ZoneOffset.UTC).year in 1..9999
                    }
                }.getOrNull()
        }
    }

    /**
     * The newest first, at most [size] of them, and `next` when there may be more: the cursor [after] which to go on.
     * Few runs may meet the filter, so it is asked of [lookedAt] runs and not of the whole ledger; a page can have
     * fewer than [size] then, or none, and still a `next`.
     */
    fun page(
        filter: Filter,
        after: Cursor?,
        size: Int,
    ): JsonObject {
        val conditions = mutableListOf("r.kind IN $KINDS")
        val values = mutableListOf<Any>()

        fun where(
            condition: String,
            vararg given: Any,
        ) {
            conditions += condition
            values.addAll(given)
        }
        // First what the two indexes find; the rest is asked of the runs that these leave.
        if (filter.state == State.RUNNING) where(filter.state.sql)
        filter.from?.let { where("r.started_at >= ?", it.atOffset(ZoneOffset.UTC)) }
        filter.to?.let { where("r.started_at < ?", it.atOffset(ZoneOffset.UTC)) }
        after?.let { where("(r.started_at, r.id) < (?, ?)", it.startedAt.atOffset(ZoneOffset.UTC), it.run) }
        val (within, given) = conditions.joinToString(" AND ") to values.toList()
        if (filter.state != State.RUNNING) filter.state?.let { where(it.sql) }
        filter.workflow?.let { where("r.recipe = ?", it) }
        filter.origin?.let { where("r.origin = ?", it) }
        filter.dryRun?.let { where("coalesce(r.dry_run, false) = ?", it) }
        if (filter.slot == null) where("r.slot IS NULL") else where("r.slot = ?", filter.slot)
        return db.readCommitted { c ->
            val last = last(c, within, given)
            last?.let { where("(r.started_at, r.id) >= (?, ?)", it.startedAt.atOffset(ZoneOffset.UTC), it.run) }
            val found = runs(c, conditions.joinToString(" AND "), values, size + 1)
            val shown = found.take(size)
            buildJsonObject {
                put("instances", JsonArray(shown.map { it.second }))
                (if (found.size > size) shown.last().first else last)?.let { put("next", it.text()) }
            }
        }
    }

    /** The last of the [lookedAt] runs that a page looks at; null when there are not so many. */
    private fun last(
        c: Connection,
        within: String,
        given: List<Any>,
    ): Cursor? =
        c
            .query(
                "SELECT r.id, r.started_at FROM automation.runs r WHERE $within " +
                    "ORDER BY r.started_at DESC, r.id DESC OFFSET ${lookedAt - 1} LIMIT 1",
                *given.toTypedArray(),
            ) { Cursor(it.instant(2)!!, it.getObject(1, UUID::class.java)) }
            .singleOrNull()

    /**
     * One run with its steps in the order they began; null when there is no such run. Of more than [mostSteps] steps
     * the first are there, and `more`.
     */
    fun of(run: UUID): JsonObject? =
        db.readCommitted { c ->
            runs(c, "r.id = ? AND r.kind IN $KINDS", listOf(run), 1).singleOrNull()?.let { (_, head) ->
                val steps = steps(c, run)
                val more = if (steps.size > mostSteps) mapOf("more" to JsonPrimitive(true)) else emptyMap()
                JsonObject(head + ("steps" to JsonArray(steps.take(mostSteps))) + more)
            }
        }

    private fun runs(
        c: Connection,
        where: String,
        values: List<Any>,
        most: Int,
    ): List<Pair<Cursor, JsonObject>> =
        c.query(
            select(where, most),
            *values.toTypedArray(),
        ) { row -> Cursor(row.instant(2)!!, row.getObject(1, UUID::class.java)) to head(row) }

    private fun head(row: ResultSet): JsonObject =
        buildJsonObject {
            put("runId", row.getString(1))
            // As the run's result names it.
            when {
                row.getString(3) != RUN_KIND_WORKFLOW -> put(row.getString(3), row.getString(4))
                row.getString(5) == SingleRecipe.WORKFLOW -> put("recipe", row.getString(4))
                else -> put("workflow", row.getString(5))
            }
            put("state", row.getString(15))
            if (row.getBoolean(14)) put("cancelled", true)
            put("client", row.getString(6))
            put("requestId", row.getString(7))
            put("key", Json.parseToJsonElement(row.getString(8)))
            row.getString(9)?.let { put("origin", it) }
            put("dryRun", row.getBoolean(10))
            row.getString(11)?.let { put("slot", it) }
            time("startedAt", row.instant(2))
            time("deadline", row.instant(12))
            time("sealedAt", row.instant(13))
            row.getString(17)?.let { path ->
                putJsonObject("step") {
                    put("path", path)
                    put("kind", row.getString(18))
                    time("since", row.instant(19))
                    put("replica", row.getString(20))
                }
            }
            row.getString(16)?.let { Json.parseToJsonElement(it) as? JsonObject }?.let { put("failure", it) }
        }

    private fun steps(
        c: Connection,
        run: UUID,
    ): List<JsonObject> =
        c.query(
            "SELECT step_path, kind, operation, write, state, effect, held_by, attempt, started_at, finished_at, " +
                "replica, CASE WHEN outcome IS DISTINCT FROM 'ok' THEN error END, failure_kind, failure_code " +
                "FROM automation.effects WHERE run_id = ? ORDER BY started_at, step_path LIMIT ${mostSteps + 1}",
            run,
        ) { row ->
            buildJsonObject {
                put("path", row.getString(1))
                put("kind", row.getString(2))
                row.getString(3)?.let { put("operation", it) }
                put("write", row.getBoolean(4))
                put("state", row.getString(5))
                row.getString(6)?.let { put("effect", it) }
                row.getString(7)?.let { put("heldBy", it) }
                put("attempt", row.getInt(8))
                time("startedAt", row.instant(9))
                time("finishedAt", row.instant(10))
                put("replica", row.getString(11))
                row.getString(12)?.let { error ->
                    putJsonObject("failure") {
                        put("kind", row.getString(13) ?: "step")
                        // The text of a door or of a database stays in the journal.
                        put("message", FailureTexts.read(error, FailureCode.stored(row.getString(14))))
                    }
                }
            }
        }

    private fun JsonObjectBuilder.time(
        name: String,
        at: Instant?,
    ) {
        at?.let { put(name, it.toString()) }
    }

    private fun ResultSet.instant(column: Int): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    internal companion object {
        /**
         * The kinds of the runs that somebody asked for. The two indexes of the list are over these, word for word;
         * without them each page would sort the table.
         */
        val KINDS = listOf(RUN_KIND_WORKFLOW, RUN_KIND_CALL, RUN_KIND_RAW).joinToString(", ", "(", ")") { "'$it'" }

        /** The runs for which [where] holds, the newest first, each with the innermost step that it is in. */
        fun select(
            where: String,
            most: Int,
        ): String =
            "SELECT r.id, r.started_at, r.kind, r.recipe, r.workflow, r.client, r.request_id, r.key::text, r.origin, " +
                "coalesce(r.dry_run, false), r.slot, r.deadline, r.sealed_at, r.cancel_requested_at IS NOT NULL, " +
                "CASE ${State.entries.joinToString(" ") { "WHEN ${it.sql} THEN '${it.wire}'" }} END, " +
                "(r.result -> 'failure')::text, s.step_path, s.kind, s.started_at, s.replica " +
                // Of a `do` or a round and what runs in it the path of the inner one is the longer.
                "FROM automation.runs r LEFT JOIN LATERAL (SELECT e.step_path, e.kind, e.started_at, e.replica " +
                "FROM automation.effects e WHERE e.run_id = r.id AND r.sealed_at IS NULL " +
                "AND e.state IN ('started', 'accepted') ORDER BY length(e.step_path) DESC, e.step_path LIMIT 1) s " +
                "ON true " +
                "WHERE $where ORDER BY r.started_at DESC, r.id DESC LIMIT $most"
    }
}
