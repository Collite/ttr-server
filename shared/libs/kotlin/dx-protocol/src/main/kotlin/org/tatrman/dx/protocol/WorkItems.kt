// SPDX-License-Identifier: Apache-2.0
package org.tatrman.dx.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Visibility belongs to the run. [DxReadJson] maps an unknown value to the proto's zero
 * value (`_UNSPECIFIED`). Consumers log and fail only that message. The queue retry rule
 * redelivers or archives it.
 */
@Serializable
enum class RunVisibility { RUN_VISIBILITY_UNSPECIFIED, CANDIDATE, ACTIVE, SHADOW }

/** `_UNSPECIFIED` follows the same handling rule as [RunVisibility]. */
@Serializable
enum class CompletionStatus { COMPLETION_STATUS_UNSPECIFIED, SUCCEEDED, FAILED, ABSTAINED, REUSED }

/**
 * Selects annotation types and visibility (`active` or `active+generation`). During reprocessing,
 * [generationProducers] names the families being rerun. The reader passes them as
 * `GET /annotations?generationProducers=` to read the generation's output for those families.
 */
@Serializable
data class InputSelector(
    val types: List<String>,
    val visibility: String,
    val generationProducers: List<String> = emptyList(),
)

/**
 * The `work_<family>[_hi]` item carries pointers only and stays within 4 KB.
 * [runId] (`<stepId>/<attempt>`) is the idempotency key for every write from the step.
 * Redelivery repeats no writes.
 */
@Serializable
data class WorkItem(
    val stepId: String,
    val attempt: Int,
    val runId: String,
    val family: String,
    val versionHash: String,
    val kind: String,
    val documentId: String,
    val version: String,
    val planId: String,
    val generation: String,
    val unitIds: List<Long>,
    val consume: InputSelector,
    val bundleRef: String? = null, // the materialized bundle (δ, LLM kinds); absent = fetch by [consume]
    val visibility: RunVisibility = RunVisibility.RUN_VISIBILITY_UNSPECIFIED,
    val priority: String, // "hi" | "lo"
    val deadlineAt: String,
) {
    init {
        require(runId == "$stepId/$attempt") { "runId must be <stepId>/<attempt>, was '$runId'" }
        require(priority == "hi" || priority == "lo") { "priority must be hi | lo" }
    }
}

/** Per-run cost and counts; zero fields are absent on the wire (the default-absent rule of [DxJson]). */
@Serializable
data class Usage(
    val latencyMs: Long = 0,
    val tokensIn: Long = 0,
    val tokensOut: Long = 0,
    val costUsd: Double = 0.0,
    val modelEcho: String = "",
    val llmCalls: Int = 0,
    val nlpCalls: Int = 0,
)

/**
 * The `done` queue message. Empty lists and strings are absent on the wire. [permanent]
 * marks a deterministic refusal so the planner can fail the step immediately.
 */
@Serializable
data class Completion(
    val runId: String,
    val stepId: String,
    val status: CompletionStatus = CompletionStatus.COMPLETION_STATUS_UNSPECIFIED,
    val annotationIds: List<Long> = emptyList(),
    val childUnitIds: List<Long> = emptyList(), // split steps
    val artefactRef: String = "",
    val usage: Usage = Usage(),
    val error: String? = null,
    val verdictIds: List<String> = emptyList(),
    val permanent: Boolean = false,
)

/**
 * The producer's DX JSON configuration follows the proto3 default-absent convention.
 * A field at its default (null, "", 0, an empty list,
 * an `_UNSPECIFIED` enum) is ABSENT, never written out. int64 ids are JSON numbers, as
 * the docwh-store REST DTOs write them (the proto3 printer's string form is accepted by
 * its parser either way). Strict on decode — unknown keys are refused — which is what
 * the fixture specs decode with, so a typo in a fixture fails CI. A consumer decodes
 * with [DxReadJson].
 */
val DxJson: Json =
    Json {
        explicitNulls = false
        encodeDefaults = false
        ignoreUnknownKeys = false
    }

/**
 * The consumer's DX JSON configuration supports rolling upgrades. Unknown
 * keys are ignored and an unknown enum value reads as its `_UNSPECIFIED` default, so a
 * field or a value a newer producer adds never makes a message undecodable for the
 * previous release — at-least-once delivery would otherwise redeliver every message of
 * a rolling deploy until the retry rule archives the whole backlog. Encodes like [DxJson].
 */
val DxReadJson: Json =
    Json(DxJson) {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
