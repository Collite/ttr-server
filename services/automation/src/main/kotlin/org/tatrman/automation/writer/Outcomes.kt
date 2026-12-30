// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/** One `batch_rows` outcome. [prior] is the state read before an `update`/`transition` (the history `from`, `-rev`). */
data class RowOutcome(
    val seq: Int,
    val status: String,
    val error: String? = null,
    val prior: JsonObject? = null,
    /** An applied transition's `state_history` sub-outcome (Amendment 2026-11-11, review-244 B1); null otherwise. */
    val history: String? = null,
    /**
     * S2.3 F-3 (✅R244-F): the instant the transition committed, journaled with `history: pending`. Every `state_history`
     * request for this row — the first or a retry — stamps it as `at`, never the retry's own time.
     */
    val committedAt: Instant? = null,
    /** review-258 B3: the door request the row was sent in (read back from the journal; never written from here). */
    val request: String? = null,
    /**
     * review-303 F3: on a `skipped · settled` row, the earlier outcome it matched — `{ run, status, error }`, the
     * original one when that match was itself settled — journaled as [org.tatrman.automation.writer.ApplyRow.SETTLED_BY].
     */
    val settledBy: JsonObject? = null,
) {
    init {
        require(status in setOf("staged", "applied", "failed", "skipped"))
        require(history == null || history in HISTORY_STATES)
    }

    companion object {
        /** A request that may have committed: never resent as if it had failed (review-235). Its rows stay `staged`. */
        const val UNKNOWN = "unknown-outcome"

        /** The durable marker set before a request leaves; found again on a retried close, it means [UNKNOWN]. */
        const val IN_FLIGHT = "in-flight"

        /** A transition's compare-and-set whose state already moved: `failed · stale-state`, the verdict stands (D-67). */
        const val STALE_STATE = "stale-state"

        /**
         * `history: pending` — journaled in the same write as the transition's `applied`; the `state_history` request
         * has not been answered. A retried close sends that request alone (an `if_absent` insert of the row's
         * deterministic id: a row that landed unacknowledged is found, not inserted again); the ERP transition is
         * never resent, and a committed close refuses while one remains.
         */
        const val HISTORY_PENDING = "pending"

        /** review-258 B3: an unknown outcome a re-read found applied ([Apply.reconcile]); D-206 F10 too. */
        const val RECONCILED = "reconciled"

        /**
         * D-206 (F10): the read of an earlier run's unknown insert failed — the row is not sent (its key may differ from
         * the earlier row's) and the code is transient, so it holds and the next re-read reads again.
         */
        const val RECONCILE_UNREAD = "reconcile-unread"

        /**
         * D-202 (F2): `skipped · settled` — an earlier sealed run of this windowed program applied the row's (entity, key,
         * op) over an overlapping window ([ApplyInput.settled]); the re-read does not send it again.
         */
        const val SETTLED = "settled"

        /** The `state_history` sub-outcomes: `pending` → `applied` | `failed` | `unknown` (a lost commit; not resent). */
        val HISTORY_STATES = setOf(HISTORY_PENDING, "applied", "failed", "unknown")

        /**
         * D-202 (F5): the `failed` codes a later attempt may not repeat — a door or transport fault, not a verdict on the
         * row. With [TRANSIENT_PREFIXES] (`worker_*`, `connection_*`) this is the whole table of transient failures;
         * every other `failed` code is settled (✅R293-C: an unnamed code settles).
         *
         * Closed over today's producers of a row-write refusal (review-293 F1):
         * - this door (`runner/Door.kt`): transient `identity`, `deadline-exceeded`, `door-transport`, `invalid-result`,
         *   `connector-unavailable`; settled `storage-unmapped`;
         * - query's row_writes path (`QueryServiceImpl.runRowWrites`/`compileRowWrites`): transient
         *   `translator_unavailable`, `validator_unavailable`, `query_unavailable` (query itself out of memory before
         *   anything went on to dispatch), `query_failed` (the catch-all, dispatch faults included);
         *   settled `unknown_world`, `world_unspecified`, `out-of-scope-read`, `row_writes_principal`,
         *   `parameter_unbound`, and translate's and validate's own plan refusals (`write_under_row_policy`, …);
         * - validate: transient `role_source_unavailable` (the role enrichment source is down, fail-closed);
         * - dispatch (`DispatchServiceImpl`): transient `no_worker_for_connection`, `no_stateful_worker_available`,
         *   `worker_stream_failed` (a prefix); settled `row_writes_schema_mismatch`, `row_writes_connection_mismatch`,
         *   `cross_database_not_supported`, `workspace_requires_session`, `session_lost` (no session on a row write);
         * - the worker: `worker_*` (a prefix), transient, the duplicate key included (D-202, ~15:45).
         */
        val TRANSIENT =
            setOf(
                "deadline-exceeded",
                "door-transport",
                "invalid-result",
                "identity",
                "connector-unavailable",
                "translator_unavailable",
                "validator_unavailable",
                "role_source_unavailable",
                "query_unavailable",
                "query_failed",
                "no_worker_for_connection",
                "no_stateful_worker_available",
                RECONCILE_UNREAD,
            )

        /** D-202 (F5): door code families that are transient as a whole (the worker's and the connection's faults). */
        val TRANSIENT_PREFIXES = listOf("worker_", "connection_")

        /**
         * D-206 (F1 residual): the `failed` codes a later attempt would repeat — a verdict on the row, not a fault. With
         * [SETTLED_PREFIXES] this is the whole table of settled failures today's producers name: this writer
         * (`stale-state`, `no-row`, `rows-affected-N`, `not-writable`, `bad-transition`, `bad-value`, `unknown-attribute`,
         * `unknown-entity`, `row_writes_key`, `row_writes_values`), the door (`storage-unmapped`), query and translate/
         * validate's plan refusals, and dispatch's and the worker's request-shape refusals (`row_writes_*`, e.g. the
         * worker's `row_writes_shape`). A code in neither table still settles at run time (✅R293-C); the classification
         * spec (`RowOutcomeHoldsSpec`) fails on one a producer names.
         */
        val SETTLED_FAILURES =
            setOf(
                STALE_STATE,
                "no-row",
                "not-writable",
                "storage-unmapped",
                "bad-transition",
                "bad-value",
                "unknown-attribute",
                "unknown-entity",
                "write_under_row_policy",
                "unknown_world",
                "world_unspecified",
                "out-of-scope-read",
                "parameter_unbound",
                "cross_database_not_supported",
                "workspace_requires_session",
                "session_lost",
            )

        /** D-206 (F1 residual): settled code families (`rows-affected-N`; every `row_writes_*` request-shape refusal). */
        val SETTLED_PREFIXES = listOf("rows-affected-", "row_writes_")

        /** D-206 (F1 residual): whether [code] is named in the transient or the settled table. */
        fun classified(code: String): Boolean =
            code in TRANSIENT ||
                TRANSIENT_PREFIXES.any { code.startsWith(it) } ||
                code in SETTLED_FAILURES ||
                SETTLED_PREFIXES.any { code.startsWith(it) }

        /**
         * `skipped · rolled-back`: the row was sent beside a row the worker failed, and the request rolled back. It
         * holds (D-206 F2): nothing of it was written.
         */
        const val ROLLED_BACK = "rolled-back"

        /** `skipped · rejected`: an operator rejected the row's held group (S2.3); a decision, it settles (D-206 F9). */
        const val REJECTED = "rejected"

        /**
         * D-202 (F5) + D-201 — the one hold rule: whether a closed row's outcome holds a windowed program's watermark.
         * Only a transient outcome holds: a `staged` row (an unknown commit, [UNKNOWN]; never resent) and a `failed`
         * row whose code is [TRANSIENT] or in a [TRANSIENT_PREFIXES] family. A settled failure does not hold — the
         * verdict stands (`stale-state`, D-67) or the refusal would repeat on every re-read (`write_under_row_policy`,
         * `not-writable`, `bad-transition`, `no-row`, `rows-affected-N`, a validation refusal). A `skipped ·
         * rolled-back` row holds (D-206 F2: its request rolled back, nothing of it was written); every other `skipped`
         * row and every `applied` row does not, whatever an applied transition's `state_history` sub-outcome (not a row
         * status, ⚑AU-S32-2).
         */
        fun holds(
            status: String,
            error: String?,
        ): Boolean =
            when (status) {
                "staged" -> true
                "failed" -> error == null || error in TRANSIENT || TRANSIENT_PREFIXES.any { error.startsWith(it) }
                "skipped" -> error == ROLLED_BACK
                else -> false
            }
    }
}

/**
 * D-202 (F2) + D-206 (F4/F5) + D-210: a batch row's identity across runs of one program — (entity, key, op, values).
 * [key] is the planned key when the planner set one ([ApplyRow.settle]), else the row's own non-empty key. [values] is a
 * digest of what the row writes ([digest]): a changed value is a new identity, so it is re-applied; an unchanged one
 * settles. The planner's keys:
 * - an insert on a **business key** — a writer-sink row (its route row's key, wiring and route) or an obligation (its
 *   entity, key and kind) — never by an id the run seeds, and with [values] = [BUSINESS_KEY]: the row exists under its
 *   key, a changed planned value is not a second row, the first proposal stands (D-210, D-67);
 * - a **current pair**: the delete by its key, with the digest of every row it precedes; each insert by its key and
 *   route, with that group digest and its own — any change in the group is a change of every member (review-303 F2).
 */
data class RowIdentity(
    val entity: String,
    val key: JsonObject,
    val op: String,
    val values: String,
) {
    companion object {
        /** Columns every run seeds in a verdict, detail or current row (the planner's `common` values, D-206 F4). */
        val SEEDED = setOf("run", "as_of", "written_at")

        /** D-210: the [values] of an insert on a business key — its values are not part of its identity. */
        const val BUSINESS_KEY = "business-key"

        /** A row's identity; null for a row without a key (an insert the plan did not key): never settled. */
        fun of(row: ApplyRow): RowIdentity? {
            row.settle?.let { return RowIdentity(row.entity, it.key, row.op, it.values) }
            val key = row.key?.takeIf { it.isNotEmpty() } ?: return null
            return RowIdentity(row.entity, key, row.op, digest(row))
        }

        /**
         * What [row] writes, as a digest: an insert its values less the [SEEDED] columns, an update its `set:`, a
         * transition its attribute and `to`, a delete nothing (a current delete carries its planned digest instead).
         */
        fun digest(row: ApplyRow): String =
            digest(
                when (row.op) {
                    "insert" -> JsonObject(requireNotNull(row.row) - SEEDED)
                    "update" -> requireNotNull(row.set)
                    "transition" ->
                        buildJsonObject {
                            put("attribute", requireNotNull(row.attribute))
                            put("to", requireNotNull(row.to))
                        }
                    else -> JsonObject(emptyMap())
                },
            )

        /**
         * A SHA-256 of [value]'s canonical text: object keys sorted, numbers by value (jsonb keeps neither order nor
         * scale) and unquoted, so the number 100 and the string "100" differ (review-303 F4).
         */
        fun digest(value: JsonElement): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
            hash.update(canonical(value).toString().toByteArray(Charsets.UTF_8))
            return "sha256:" + hash.digest().joinToString("") { "%02x".format(it) }
        }

        private fun canonical(value: JsonElement): JsonElement =
            when (value) {
                is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
                is JsonArray -> JsonArray(value.map(::canonical))
                is JsonNull -> value
                is JsonPrimitive ->
                    if (value.isString || value.booleanOrNull != null) {
                        value
                    } else {
                        value.content.toBigDecimalOrNull()?.let {
                            @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
                            kotlinx.serialization.json.JsonUnquotedLiteral(it.stripTrailingZeros().toPlainString())
                        } ?: value
                    }
            }
    }
}

/**
 * D-206 + review-303 F1/F3: what earlier runs of a windowed program settled ([ApplyInput.settled]: each identity → the
 * outcome it matched, `{ run, status, error }`) and left unknown ([ApplyInput.unknown]). Per (entity, key, op), only the
 * latest run that wrote it counts.
 */
data class Settlement(
    val settled: Map<RowIdentity, JsonObject> = emptyMap(),
    val unknown: Map<RowIdentity, List<ApplyRow>> = emptyMap(),
)

/**
 * AU contracts §4's multi-entity apply subset. This is a preview, never an executable DML plan.
 * EN RowBatch targets one entity/table and calls its values `values`; AU carries ordered entity rows,
 * explicit set/transition fields and a run. D-105 adds a key-scoped current delete to the journal.
 * S2.1 only plans; S2.2 sends the door's D-163 row_writes wire after its producer release, including
 * writable/state/history checks. No Platform entry API is used.
 */
@Serializable
data class ApplyRow(
    val seq: Int,
    val entity: String,
    val op: String,
    val key: JsonObject? = null,
    val row: JsonObject? = null,
    val set: JsonObject? = null,
    val attribute: String? = null,
    val from: List<String> = emptyList(),
    val to: JsonElement? = null,
    val history: Boolean? = null,
    val group: JsonObject? = null,
    /**
     * D-206 (F4/F5): the settle identity's key and values digest, when the planner sets them — a writer-sink or
     * obligation insert (keyed by its route row, the values less what the run seeds) and a current delete (the digest of
     * the rows it precedes). Kept in `batch_rows.row` as [SETTLE] evidence; never part of the public apply JSON.
     */
    @kotlinx.serialization.Transient val settle: SettleKey? = null,
) {
    init {
        require(seq > 0 && entity.isNotBlank())
        require(op in setOf("insert", "update", "transition", "delete"))
        require((op == "insert") == (row != null))
        require((op == "update") == (set != null))
        require((op == "transition") == (attribute != null && to != null && to != JsonNull))
        require(op == "insert" || !key.isNullOrEmpty())
        require(key == null || key.values.none { it == JsonNull || it !is JsonPrimitive })
        require(op == "transition" || (attribute == null && from.isEmpty() && to == null && history == null))
    }

    /** batch_rows.row keeps inserts directly, and the named set/transition payload for other operations. */
    fun storedRow(): JsonObject =
        if (op == "insert") {
            requireNotNull(row)
        } else {
            buildJsonObject {
                set?.let { put("set", it) }
                attribute?.let { put("attribute", it) }
                if (from.isNotEmpty()) put("from", JsonArray(from.map(::JsonPrimitive)))
                to?.let { put("to", it) }
                history?.let { put("history", it) }
            }
        }

    companion object {
        /** `batch_rows.row` key of an applied transition's history sub-outcome (the payload's `history` is §4's flag). */
        const val HISTORY_OUTCOME = "history_outcome"

        /** S2.3 F-3: the instant the transition committed, journaled with `history: pending`; a resent history stamps it. */
        const val HISTORY_AT = "history_at"

        /** S2.3: who decided a held row's group (commit or reject), and when; apply evidence, not §4. */
        const val DECIDED = "decided"

        /**
         * review-258 B3 (D-188): the door request a row was sent in, journaled with its in-flight mark — the rows of
         * one request committed together or not at all. Not an attribute name (`:`), so an insert keeps it apart too.
         */
        const val REQUEST = "automation:request"

        /** D-206: the planned [SettleKey], kept beside the payload (not an attribute name, `:`). */
        const val SETTLE = "automation:settle"

        /** review-303 F3: on a `skipped · settled` row, the earlier outcome it matched (`{ run, status, error }`). */
        const val SETTLED_BY = "settled_by"

        /** The apply evidence kept beside a row's §4 payload in `batch_rows.row`. */
        val EVIDENCE = setOf("prior", HISTORY_OUTCOME, HISTORY_AT, DECIDED, REQUEST, SETTLE, SETTLED_BY)

        fun restore(
            seq: Int,
            entity: String,
            op: String,
            key: JsonElement?,
            data: JsonElement?,
            group: JsonElement?,
        ): ApplyRow {
            // S2.2 keeps the answered `prior` and a transition's history sub-outcome beside the payload: apply
            // evidence, not §4.
            val fields =
                if (op == "insert") {
                    mapOf<String, JsonElement>(
                        "row" to JsonObject(requireNotNull(data).jsonObject - REQUEST - SETTLE - SETTLED_BY),
                    )
                } else {
                    requireNotNull(data).jsonObject - EVIDENCE
                }
            val settle = (data as? JsonObject)?.get(SETTLE)?.let { Json.decodeFromJsonElement<SettleKey>(it) }
            return Json
                .decodeFromJsonElement<ApplyRow>(
                    JsonObject(
                        fields +
                            buildJsonObject {
                                put("seq", seq)
                                put("entity", entity)
                                put("op", op)
                                key?.let { put("key", it) }
                                group?.let { put("group", it) }
                            },
                    ),
                ).copy(settle = settle)
        }

        /** `batch_rows.row` as journaled: [storedRow] and, when the planner set it, the [SETTLE] evidence. */
        fun journaled(row: ApplyRow): JsonObject =
            row.settle?.let { JsonObject(row.storedRow() + (SETTLE to Json.encodeToJsonElement(it))) }
                ?: row.storedRow()
    }
}

/**
 * D-206 (F4/F5): a row's planned settle identity parts — [key], the route row's key (never an id the run seeds), and
 * [values], the digest of what the row writes less the run-seeded values (`RowIdentity.digest`).
 */
@Serializable
data class SettleKey(
    val key: JsonObject,
    val values: String,
)
