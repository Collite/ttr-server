// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** How a run was closed, as the ledger keeps it. */
@Serializable
data class CloseResult(
    val status: String,
    val batch: RunBatch,
    val protocolRef: String,
)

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
