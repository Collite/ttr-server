// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.approvals

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.tatrman.automation.bundle.Approvable
import org.tatrman.automation.bundle.PreviewPerson
import org.tatrman.automation.journal.exec
import org.tatrman.automation.journal.query
import org.tatrman.automation.journal.readCommitted
import org.tatrman.automation.ledger.approvalLock
import org.tatrman.automation.workflow.PageCursor
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import javax.sql.DataSource

/** The approvals as somebody reads them, whatever has become of them, and how one is taken back. */
class ApprovalRows(
    private val db: DataSource,
) {
    /** Every approval for which all that is given here holds. */
    data class Filter(
        val slot: String? = null,
        /** The person whose preview it was. */
        val person: PreviewPerson? = null,
        val obj: String? = null,
        val kind: String? = null,
        val fingerprint: String? = null,
    )

    fun of(id: UUID): JsonObject? = db.readCommitted { c -> of(c, id) }

    /** The record that stands for [piece]; null when it is not approved. Of several the oldest, which the write answers too. */
    internal fun standing(piece: Approvable): JsonObject? =
        db.readCommitted { c ->
            records(
                c,
                "WHERE a.kind = ? AND a.object = ? AND $FINGERPRINT = ? AND a.status = 'approved' " +
                    "ORDER BY a.at, a.id LIMIT 1",
                piece.kind,
                piece.name,
                piece.fingerprint,
            ).singleOrNull()?.second
        }

    /** The newest first, at most [size] of them, and `next` when there are more: the cursor [after] which to go on. */
    fun page(
        filter: Filter,
        after: PageCursor?,
        size: Int,
    ): JsonObject {
        val conditions = mutableListOf("true")
        val values = mutableListOf<Any>()

        fun where(
            condition: String,
            vararg given: Any,
        ) {
            conditions += condition
            values.addAll(given)
        }
        filter.slot?.let { where("a.slot = ?", it) }
        filter.person?.let { where("a.slot_issuer = ? AND a.slot_subject = ?", it.issuer, it.subject) }
        filter.obj?.let { where("a.object = ?", it) }
        filter.kind?.let { where("a.kind = ?", it) }
        filter.fingerprint?.let { where("$FINGERPRINT = ?", it) }
        after?.let { where("(a.at, a.id) < (?, ?)", it.at.atOffset(ZoneOffset.UTC), it.id) }
        val found =
            db.readCommitted { c ->
                val which = "WHERE ${conditions.joinToString(" AND ")} ORDER BY a.at DESC, a.id DESC LIMIT ${size + 1}"
                records(c, which, *values.toTypedArray())
            }
        val shown = found.take(size)
        return buildJsonObject {
            put("approvals", JsonArray(shown.map { it.second }))
            if (found.size > size) put("next", shown.last().first.text())
        }
    }

    /**
     * Takes the approval [id] back and answers its record; null when there is none. One that is not approved any more stays
     * as it is, so the first to withdraw it is the one who is named.
     */
    fun withdraw(
        id: UUID,
        by: String,
        note: String,
    ): JsonObject? =
        db.readCommitted { c ->
            val lock =
                c
                    .query("SELECT kind, object FROM automation.approvals WHERE id = ?", id) {
                        approvalLock(it.getString(1), it.getString(2))
                    }.singleOrNull() ?: return@readCommitted null
            // An approval of the same piece waits, and then does not find this one.
            c.query("SELECT pg_advisory_xact_lock(hashtext(?))", lock) { }
            c.exec(
                "UPDATE automation.approvals SET status = 'withdrawn', withdrawn_by = ?, withdrawn_at = now(), " +
                    "withdrawn_note = ? WHERE id = ? AND status = 'approved'",
                by,
                note,
                id,
            )
            of(c, id)
        }

    private fun of(
        c: Connection,
        id: UUID,
    ): JsonObject? = records(c, "WHERE a.id = ?", id).singleOrNull()?.second

    private fun records(
        c: Connection,
        which: String,
        vararg values: Any,
    ): List<Pair<PageCursor, JsonObject>> =
        c.query("$SELECT $which", *values) { row ->
            PageCursor(checkNotNull(row.moment("at")).toInstant(), row.getObject("id", UUID::class.java)) to record(row)
        }

    private fun record(row: ResultSet): JsonObject =
        buildJsonObject {
            for (name in listOf("id", "objectKind", "object", "kind", "fingerprint", "status", "approver")) {
                put(name, row.getString(name))
            }
            put("at", row.time("at"))
            put("note", row.getString("note"))
            put("slot", row.getString("slot"))
            put("checks", Json.parseToJsonElement(row.getString("checks")))
            row.getString("scores")?.let { put("scores", Json.parseToJsonElement(it)) }
            put("toolchain", row.getString("toolchain"))
            row.time("withdrawn_at")?.let { at ->
                putJsonObject("withdrawn") {
                    put("by", row.getString("withdrawn_by"))
                    put("at", at)
                    put("note", row.getString("withdrawn_note"))
                }
            }
        }

    private fun ResultSet.time(column: String): String? = moment(column)?.toInstant()?.toString()

    private fun ResultSet.moment(column: String): OffsetDateTime? = getObject(column, OffsetDateTime::class.java)

    private companion object {
        /** The one of its fingerprints that an approval is of. A row of a text or of values names both. */
        const val FINGERPRINT = "CASE a.kind WHEN 'recipe' THEN a.fp_text WHEN 'values' THEN a.fp_values ELSE a.fp END"

        const val SELECT =
            "SELECT a.id, a.object_kind AS \"objectKind\", a.object, a.kind, $FINGERPRINT AS fingerprint, a.status, " +
                "a.approver, a.at, a.note, a.slot, a.checks::text AS checks, a.scores::text AS scores, a.toolchain, " +
                "a.withdrawn_by, a.withdrawn_at, a.withdrawn_note FROM automation.approvals a"
    }
}
