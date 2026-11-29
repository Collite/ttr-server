// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/** Observation of committed state. The runtime reader needs neither an execution session nor a current bundle. */
@Serializable
data class RunProgress(
    val runId: String,
    val status: String,
    val verdict: VerdictSummary? = null,
    val guards: List<GuardResult> = emptyList(),
    val mode: String? = null,
    val protocolRef: String,
    val recipe: String? = null,
    val program: String? = null,
    val deployment: String? = null,
    val runAs: String? = null,
    val author: String? = null,
    val asOf: String? = null,
    val bundle: String? = null,
    val fingerprints: RunFingerprints? = null,
    val dryRun: Boolean? = null,
    val replayOf: String? = null,
    val startedAt: String? = null,
    val endedAt: String? = null,
    val error: JsonElement? = null,
    val batch: RunBatch? = null,
    val actions: List<org.tatrman.automation.apply.DryRunAction> = emptyList(),
    val warnings: List<EvaluationWarning> = emptyList(),
    /** S3.5: `recipe · query · perform · answer`. */
    val kind: String? = null,
    /** S3.5 (contract 3): an answer run's decision. */
    val answer: AnswerOutcome? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val routeHistory: RouteHistoryAvailability? = null,
)

@Serializable
data class RunFingerprints(
    val text: String?,
    val values: String?,
    val program: String?,
    val deployment: String?,
    val model: String?,
)

@Serializable
data class RunBatch(
    val id: String,
    val state: String,
    val rows: Int,
    /** S3.5 (contract 4): the batch's held rows no decision has reached yet; null when the batch holds none. */
    val held: Int? = null,
)

@Serializable
data class EvaluationPending(
    val runId: String,
    val status: String = "running",
    val location: String,
)

/** Availability of successful historical route evidence for an authorized recipe run after close. */
@Serializable
enum class RouteHistoryAvailability(
    val wire: String,
) {
    @SerialName("available")
    AVAILABLE("available"),

    @SerialName("unrecorded")
    UNRECORDED("unrecorded"),

    @SerialName("expired")
    EXPIRED("expired"),

    @SerialName("suppressed")
    SUPPRESSED("suppressed"),
}
