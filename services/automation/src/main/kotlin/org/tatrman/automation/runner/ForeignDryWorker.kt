// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.runner

/**
 * Run-scoped interface for the verified, dry-only foreign step. The service installs no worker by default.
 * A worker must return one Arrow IPC stream and honor coroutine cancellation.
 */
fun interface ForeignDryWorker {
    suspend fun evaluate(
        inputName: String,
        outputName: String,
        verifiedBody: String,
        input: ByteArray,
    ): ByteArray
}
