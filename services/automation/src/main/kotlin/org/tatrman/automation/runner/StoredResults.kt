// SPDX-License-Identifier: Apache-2.0
@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package org.tatrman.automation.runner

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.tatrman.automation.writer.ApplyRow

/** The decision of a past answer run, on `GET /runs/{id}`: [batch] is the batch of the run it answered. */
@Serializable
data class AnswerOutcome(
    val original: String,
    val batch: String,
    val key: JsonObject,
    val decision: String,
    val by: String,
    val applied: Int,
    val skipped: Int,
    val failed: Int = 0,
    val unknown: Int,
    val replayed: Boolean = false,
)

@Serializable
data class RouteSummary(
    val rowCount: Long,
    val ref: String,
    val detail: Map<String, String> = emptyMap(),
)

@Serializable
data class VerdictSummary(
    val routes: Map<String, RouteSummary>,
    val none: Long,
)

/** The evaluate response is also the immutable decision section recorded by the journal callback. */
@Serializable
data class EvaluationResult(
    val verdict: VerdictSummary,
    val guards: List<GuardResult>,
    val mode: String? = null,
    val warnings: List<EvaluationWarning> = emptyList(),
)

/** Non-refusing observations retained with the immutable evaluation. */
@Serializable
data class EvaluationWarning(
    val code: String,
    val port: String,
    val rows: Int,
)

/** Stable evidence for evaluate/protocol. It names policy and island, never candidate values or credentials. */
@Serializable
data class GuardResult(
    val code: String,
    val island: String,
    val status: String,
)

internal val guardResultOrder = compareBy(GuardResult::island, GuardResult::code)

/** One route row × wiring. Connector actions remain evidence; no fictitious model DML is synthesized for them. */
@Serializable
data class DryRunAction(
    val key: JsonObject,
    val route: String,
    val action: String,
    val sink: String,
    val arguments: JsonObject,
    val batchRows: List<Int>,
    val would: String? = null,
    @EncodeDefault val event: String = "preview",
    @EncodeDefault val dryRun: Boolean = true,
    /**
     * S3.5 (contract 4): on `GET /runs/{id}`, the decision on the action's held rows — `{ decision, by, at, answer? }`;
     * null while undecided or never held. Status evidence, never stored with the action.
     */
    val decided: JsonObject? = null,
) {
    init {
        // S2.2: a wet run journals the same evidence at evaluate (dryRun false); its rows apply at close.
        require(event == "preview")
    }
}

/**
 * S2.2: a row's apply status (`staged · applied · failed · skipped`), its error, the `prior` it read and, on an applied
 * transition, its `state_history` sub-outcome (`pending · applied · failed · unknown`, Amendment 2026-11-11).
 */
@Serializable
data class BatchRowStatus(
    val seq: Int,
    val status: String,
    val error: String? = null,
    val prior: JsonObject? = null,
    val history: String? = null,
    /** S2.3 F-3: the transition's commit instant, recorded with `history: pending`. */
    val historyAt: String? = null,
    /** S2.3: `{ decision: commit|reject, by, at }` on a held row once its group is decided. */
    val decided: JsonObject? = null,
)

/** Public apply envelope; action descriptions are read through run status and protocol. */
@Serializable
data class RunBatchPlan(
    val batch: String,
    val run: String,
    val rows: List<ApplyRow>,
    val mode: String,
    val statuses: List<BatchRowStatus> = emptyList(),
)
