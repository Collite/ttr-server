// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Whether the process would have ended by what [work] met. */
internal suspend fun endsTheProcess(work: suspend () -> Unit): Boolean {
    val told = CompletableFuture<Unit>()
    EndOfMemory.install(EndOfMemory(Duration.ofMinutes(1), { told.complete(Unit) }, {}, {}))
    try {
        runCatching { work() }
        return try {
            told.get(500, TimeUnit.MILLISECONDS)
            true
        } catch (_: TimeoutException) {
            false
        }
    } finally {
        EndOfMemory.ofProcess = null
    }
}
