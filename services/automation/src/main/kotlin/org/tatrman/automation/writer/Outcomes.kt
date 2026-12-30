// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.writer

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The codes that `batch_rows.error` and a transition's history sub-outcome carry. */
object RowOutcome {
    /** A transition's compare-and-set whose state already moved: `failed · stale-state`, the verdict stands (D-67). */
    const val STALE_STATE = "stale-state"

    /** `history: pending`: the transition is applied, and its `state_history` request has not been answered. */
    const val HISTORY_PENDING = "pending"

    /** An unknown outcome that a later read found applied. */
    const val RECONCILED = "reconciled"

    /** `skipped · settled`: an earlier run of the windowed program applied the row, so it was not sent again. */
    const val SETTLED = "settled"

    /** `skipped · rejected`: the row's held group was rejected; nothing of it was written. */
    const val REJECTED = "rejected"
}

/**
 * AU contracts §4's multi-entity apply subset, as `batch_rows` keeps it: ordered entity rows with explicit
 * set/transition fields. It is read for a past run's batch and never sent.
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

        /** The key by which a windowed program knew a row again, kept beside the payload (not an attribute name, `:`). */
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
            return Json.decodeFromJsonElement<ApplyRow>(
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
            )
        }
    }
}
