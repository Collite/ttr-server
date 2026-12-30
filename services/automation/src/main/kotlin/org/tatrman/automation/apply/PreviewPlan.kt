// SPDX-License-Identifier: Apache-2.0
@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package org.tatrman.automation.apply

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.tatrman.automation.runner.DryRunAction
import org.tatrman.automation.runner.RunBatchPlan
import org.tatrman.automation.writer.ApplyRow

@Serializable
data class PreviewPlan(
    val batch: String,
    val run: String,
    val rows: List<ApplyRow>,
    val actions: List<DryRunAction>,
    @EncodeDefault val mode: String = "preview",
    @kotlinx.serialization.Transient val source: PlanSource? = null,
    @kotlinx.serialization.Transient val groups: List<ApplyGroup> = emptyList(),
    @kotlinx.serialization.Transient val candidateKeys: List<JsonObject> = emptyList(),
) {
    init {
        require(mode == "preview")
        require(rows.map { it.seq } == (1..rows.size).toList())
        require(actions.all { a -> a.batchRows.all { it in 1..rows.size } })
    }

    fun evidence(): PreviewWrites = PreviewWrites(batch, rows.size, rows.groupingBy { it.entity }.eachCount())
}

@Serializable
data class PreviewWrites(
    val batch: String,
    val rows: Int,
    val entities: Map<String, Int>,
    @EncodeDefault val state: String = "preview",
)

/** S2.2: the durable state a close reads before it applies an `auto` batch. */
data class ApplyState(
    val batch: java.util.UUID,
    val runAs: String,
    val status: org.tatrman.automation.ledger.RunStatus,
    val dryRun: Boolean,
    val plan: RunBatchPlan,
    val actions: List<DryRunAction>,
    /** Rows an earlier close attempt already marked (in flight or answered). */
    val recorded: Map<Int, org.tatrman.automation.writer.RowOutcome>,
    /** The run's original absolute deadline (`started_at` + budget): the apply and the close never pass it. */
    val deadline: java.time.Instant,
    /** D-202 (F2) + D-206: what earlier runs of this windowed program settled over an overlapping window. */
    val settled: Map<org.tatrman.automation.writer.RowIdentity, JsonObject> = emptyMap(),
    /** D-206 (F10): the inserts earlier runs left unknown, by identity ([org.tatrman.automation.writer.ApplyInput.unknown]). */
    val unknown: Map<org.tatrman.automation.writer.RowIdentity, List<ApplyRow>> = emptyMap(),
)

/** Pinned planning inputs; never part of the public apply JSON. */
data class PlanSource(
    val verdict: org.tatrman.automation.bundle.ManifestVerdictSchema?,
    val storages: Map<String, String>,
    val ledgerStorage: String,
    val obligationStorage: String? = null,
    /** S2.2: where a transition's `state_history` row goes (unbound placement, D-118); null = no storage takes it. */
    val historyStorage: String? = null,
    /** The world's `writable:` entries per storage name, as resolved at Open (⚑AU-P2-4). */
    val writable: Map<String, List<String>> = emptyMap(),
)

/** Detail/current rows share their verdict entity's transaction, preserving global seq within it. */
data class ApplyGroup(
    val storage: String,
    val entity: String,
    val rows: List<ApplyRow>,
)
