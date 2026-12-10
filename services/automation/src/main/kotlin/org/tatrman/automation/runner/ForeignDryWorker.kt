// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

/** The verified port declarations and bytes of one dry call. The budget is the time left at dispatch. */
class ForeignDryCall(
    val inputName: String,
    val outputName: String,
    val verifiedBody: String,
    val bodyHash: String,
    val inputFields: List<ForeignField>,
    val outputFields: List<ForeignField>,
    val keys: List<String>,
    val input: ByteArray,
    val budgetMillis: Long,
)

/** A worker returns one Arrow IPC stream and honors cancellation. The application installs none by default. */
fun interface ForeignDryWorker {
    suspend fun evaluate(call: ForeignDryCall): ByteArray
}
