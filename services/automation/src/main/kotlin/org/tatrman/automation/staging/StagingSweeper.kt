// SPDX-License-Identifier: Apache-2.0
package org.tatrman.automation.staging

import org.tatrman.automation.EndOfMemory
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import org.tatrman.automation.databaseError
import org.tatrman.automation.ledger.StagingRetention

/** A task of the upkeep; its shutdown joins the current pass. */
class StagingSweeper(
    private val retention: StagingRetention,
    private val store: StagingStore,
) {
    suspend fun sweep() {
        val candidates = withContext(Dispatchers.IO) { retention.candidates() }
        for (id in candidates) {
            currentCoroutineContext().ensureActive()
            // Once fenced, finish this run's cleanup even when the maintenance job is shutting down.
            withContext(NonCancellable) {
                try {
                    if (withContext(Dispatchers.IO) { retention.fence(id) }) {
                        withContext(Dispatchers.IO) { retention.sweep(id, store::deleteRun) }
                    }
                } catch (e: Exception) {
                    EndOfMemory.tell(e)
                    log.warn("staging cleanup failed for run {}; the next pass will retry{}", id, e.databaseError(), e)
                }
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(StagingSweeper::class.java)
    }
}
